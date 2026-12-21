package com.siliconroute.eda;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.siliconroute.eda.YosysCell.BitRef;

public class YosysNetlistImporter {

	// ========================================
	// CUSTOM IMPORT EXCEPTION
	// ========================================

	public static class NetlistImportException extends IOException {

		private static final long serialVersionUID = 1L;

		public NetlistImportException(String message) {

			super(message);

		}

		public NetlistImportException(String message, Throwable cause) {

			super(message, cause);

		}

	}

	// ========================================
	// AUTOMATIC MODULE SELECTION
	// ========================================

	public YosysDesign importNetlist(Path path) throws IOException {

		return importNetlist(path, null);

	}

	// ========================================
	// EXPLICIT MODULE SELECTION
	// ========================================

	public YosysDesign importNetlist(Path path, String requestedModule) throws IOException {

		Objects.requireNonNull(path, "Path is null");

		if (!Files.isRegularFile(path)) {

			throw new NetlistImportException("Netlist file not found: " + path);

		}

		try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {

			return importFromReader(reader, requestedModule);

		} catch (IOException e) {

			throw new NetlistImportException(

					"Import failed for " + path + ": " + e.getMessage(),

					e

			);

		}

	}

	// ========================================
	// PARSE JSON FROM READER
	// ========================================

	public YosysDesign importFromReader(Reader reader, String requestedModule) throws NetlistImportException {

		Objects.requireNonNull(reader);

		try {

			JsonElement parsed = JsonParser.parseReader(reader);

			if (!parsed.isJsonObject()) {

				throw new IllegalArgumentException("JSON root must be an object");

			}

			JsonObject root = parsed.getAsJsonObject();

			JsonObject modules = requireObject(root, "modules");

			String moduleName = selectModule(modules, requestedModule);

			JsonObject module = requireObject(modules, moduleName);

			YosysDesign design = new YosysDesign(moduleName);

			// Import all hardware objects

			importPorts(module, design);

			importCells(module, design);

			importNamedSignals(module, design);

			// Automatically build electrical nets

			design.buildConnectivity();

			return design;

		} catch (RuntimeException e) {

			throw new NetlistImportException(

					"Invalid Yosys netlist: " + e.getMessage(),

					e

			);

		}

	}

	// ========================================
	// SELECT MODULE
	// ========================================

	private String selectModule(JsonObject modules, String requestedModule) {

		if (modules.size() == 0) {

			throw new IllegalArgumentException("No modules found");

		}

		// Explicit module selection

		if (requestedModule != null && !requestedModule.isBlank()) {

			if (!modules.has(requestedModule)) {

				throw new IllegalArgumentException(

						"Module not found: " + requestedModule

								+ ". Available modules: " + modules.keySet()

				);

			}

			return requestedModule;

		}

		// Single module selection

		if (modules.size() == 1) {

			return modules.keySet().iterator().next();

		}

		// Find module marked as top

		List<String> topModules = new ArrayList<>();

		for (Map.Entry<String, JsonElement> entry : modules.entrySet()) {

			JsonObject module = entry.getValue().getAsJsonObject();

			JsonObject attributes = optionalObject(module, "attributes");

			if (readFlag(attributes, "top")) {

				topModules.add(entry.getKey());

			}

		}

		if (topModules.size() == 1) {

			return topModules.get(0);

		}

		throw new IllegalArgumentException(

				"Cannot select a unique top module. " + "Specify a module name. "

						+ "Available modules: " + modules.keySet()

		);

	}

	// ========================================
	// IMPORT EXTERNAL PORTS
	// ========================================

	private void importPorts(JsonObject module, YosysDesign design) {

		JsonObject ports = requireObject(module, "ports");

		for (Map.Entry<String, JsonElement> entry : ports.entrySet()) {

			String portName = entry.getKey();

			try {

				JsonObject port = entry.getValue().getAsJsonObject();

				String direction = readDirection(requireString(port, "direction"));

				List<BitRef> bits = parseBits(requireArray(port, "bits"));

				int offset = readOptionalInt(port, "offset", 0);

				boolean upto = readFlag(port, "upto");

				boolean signed = readFlag(port, "signed");

				YosysPort yosysPort = new YosysPort(

						portName,

						direction,

						bits,

						offset,

						upto,

						signed

				);

				design.addPort(yosysPort);

			} catch (RuntimeException e) {

				throw new IllegalArgumentException(

						"Port '" + portName + "': " + e.getMessage(),

						e

				);

			}

		}

	}

	// ========================================
	// IMPORT INTERNAL CELLS
	// ========================================

	private void importCells(JsonObject module, YosysDesign design) {

		JsonObject cells = requireObject(module, "cells");

		for (Map.Entry<String, JsonElement> entry : cells.entrySet()) {

			String cellName = entry.getKey();

			try {

				JsonObject cell = entry.getValue().getAsJsonObject();

				String type = requireString(cell, "type");

				Map<String, String> directions = new LinkedHashMap<>();

				Map<String, List<BitRef>> connections = new LinkedHashMap<>();

				// ----------------------------
				// Known metadata cell
				// ----------------------------

				if ("$scopeinfo".equals(type)) {

					YosysCell metadata = new YosysCell(

							cellName,

							type,

							Map.of(),

							Map.of()

					);

					design.addCell(metadata);

					continue;

				}

				// ----------------------------
				// Read pin directions
				// ----------------------------

				JsonObject pinDirections = optionalObject(cell, "port_directions");

				for (Map.Entry<String, JsonElement> pin : pinDirections.entrySet()) {

					String direction = readDirection(

							requireString(pinDirections, pin.getKey())

					);

					directions.put(pin.getKey(), direction);

				}

				// ----------------------------
				// Read pin connections
				// ----------------------------

				JsonObject pinConnections = requireObject(cell, "connections");

				for (Map.Entry<String, JsonElement> pin : pinConnections.entrySet()) {

					String pinName = pin.getKey();

					List<BitRef> bits = parseBits(

							requireArray(pinConnections, pinName)

					);

					connections.put(pinName, bits);

					// Do not guess missing directions

					directions.putIfAbsent(pinName, "unknown");

				}

				// ----------------------------
				// Construct hardware cell
				// ----------------------------

				YosysCell yosysCell = new YosysCell(

						cellName,

						type,

						directions,

						connections

				);

				design.addCell(yosysCell);

			} catch (RuntimeException e) {

				throw new IllegalArgumentException(

						"Cell '" + cellName + "': " + e.getMessage(),

						e

				);

			}

		}

	}

	// ========================================
	// IMPORT NAMED SIGNALS AND ALIASES
	// ========================================

	private void importNamedSignals(JsonObject module, YosysDesign design) {

		JsonObject netnames = optionalObject(module, "netnames");

		for (Map.Entry<String, JsonElement> entry : netnames.entrySet()) {

			String signalName = entry.getKey();

			try {

				JsonObject signal = entry.getValue().getAsJsonObject();

				List<BitRef> bits = parseBits(

						requireArray(signal, "bits")

				);

				int offset = readOptionalInt(signal, "offset", 0);

				boolean upto = readFlag(signal, "upto");

				// Preserve original named signal

				design.addNamedSignal(signalName, bits);

				// Register declared Verilog indices

				for (int position = 0; position < bits.size(); position++) {

					int verilogIndex;

					if (upto) {

						verilogIndex = Math.addExact(

								offset,

								bits.size() - 1 - position

						);

					} else {

						verilogIndex = Math.addExact(offset, position);

					}

					String alias;

					if (bits.size() == 1 && offset == 0 && !upto) {

						alias = signalName;

					} else {

						alias = signalName + "[" + verilogIndex + "]";

					}

					design.addNetAlias(alias, bits.get(position));

				}

			} catch (RuntimeException e) {

				throw new IllegalArgumentException(

						"Named signal '" + signalName + "': " + e.getMessage(),

						e

				);

			}

		}

	}

	// ========================================
	// CONVERT JSON BIT ARRAY
	// ========================================

	private List<BitRef> parseBits(JsonArray array) {

		List<BitRef> result = new ArrayList<>();

		for (JsonElement element : array) {

			result.add(parseBit(element));

		}

		return List.copyOf(result);

	}

	// ========================================
	// CONVERT ONE BIT
	// ========================================

	private BitRef parseBit(JsonElement element) {

		if (!element.isJsonPrimitive()) {

			throw new IllegalArgumentException("Invalid bit value: " + element);

		}

		JsonPrimitive primitive = element.getAsJsonPrimitive();

		// Numeric signal ID

		if (primitive.isNumber()) {

			int signalId = primitive.getAsBigDecimal().intValueExact();

			return BitRef.signal(signalId);

		}

		// String constant

		if (primitive.isString()) {

			String constant = primitive.getAsString();

			return switch (constant) {

			case "0", "1", "x", "z" -> BitRef.constant(constant);

			default -> throw new IllegalArgumentException(

					"Invalid logic constant: " + constant

				);

			};

		}

		throw new IllegalArgumentException(

				"Bit must be a signal ID or constant: " + element

		);

	}

	// ========================================
	// VALIDATE DIRECTION
	// ========================================

	private String readDirection(String direction) {

		return switch (direction) {

		case "input", "output", "inout", "unknown" -> direction;

		default -> throw new IllegalArgumentException(

				"Invalid direction: " + direction

			);

		};

	}

	// ========================================
	// REQUIRED JSON OBJECT
	// ========================================

	private JsonObject requireObject(JsonObject parent, String key) {

		JsonElement element = parent.get(key);

		if (element == null || !element.isJsonObject()) {

			throw new IllegalArgumentException(

					"Missing or invalid object: " + key

			);

		}

		return element.getAsJsonObject();

	}

	// ========================================
	// OPTIONAL JSON OBJECT
	// ========================================

	private JsonObject optionalObject(JsonObject parent, String key) {

		if (!parent.has(key)) {

			return new JsonObject();

		}

		return requireObject(parent, key);

	}

	// ========================================
	// REQUIRED JSON ARRAY
	// ========================================

	private JsonArray requireArray(JsonObject parent, String key) {

		JsonElement element = parent.get(key);

		if (element == null || !element.isJsonArray()) {

			throw new IllegalArgumentException(

					"Missing or invalid array: " + key

			);

		}

		return element.getAsJsonArray();

	}

	// ========================================
	// REQUIRED STRING
	// ========================================

	private String requireString(JsonObject parent, String key) {

		JsonElement element = parent.get(key);

		if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {

			throw new IllegalArgumentException(

					"Missing or invalid string: " + key

			);

		}

		return element.getAsString();

	}

	// ========================================
	// OPTIONAL INTEGER
	// ========================================

	private int readOptionalInt(JsonObject parent, String key, int defaultValue) {

		if (!parent.has(key)) {

			return defaultValue;

		}

		JsonElement element = parent.get(key);

		if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {

			throw new IllegalArgumentException(

					"Invalid integer property: " + key

			);

		}

		return element.getAsBigDecimal().intValueExact();

	}

	// ========================================
	// READ YOSYS BOOLEAN FLAG
	// ========================================

	private boolean readFlag(JsonObject parent, String key) {

		if (!parent.has(key)) {

			return false;

		}

		JsonElement element = parent.get(key);

		if (!element.isJsonPrimitive()) {

			throw new IllegalArgumentException(

					"Invalid flag: " + key

			);

		}

		JsonPrimitive primitive = element.getAsJsonPrimitive();

		// Boolean representation

		if (primitive.isBoolean()) {

			return primitive.getAsBoolean();

		}

		// Numeric representation

		if (primitive.isNumber()) {

			int value = primitive.getAsBigDecimal().intValueExact();

			if (value == 0) {

				return false;

			}

			if (value == 1) {

				return true;

			}

		}

		// Yosys binary string representation

		if (primitive.isString()) {

			String value = primitive.getAsString();

			if (value.matches("0+")) {

				return false;

			}

			if (value.matches("0*1")) {

				return true;

			}

		}

		throw new IllegalArgumentException(

				"Unsupported flag value for " + key + ": " + element

		);

	}

	// ========================================
	// TEST ASSERTION HELPER
	// ========================================

	private static void require(boolean condition, String message) {

		if (!condition) {

			throw new IllegalStateException(

					"TEST FAILED: " + message

			);

		}

	}

	// ========================================
	// TEST HEADER
	// ========================================

	private static void printTestHeader(String title) {

		System.out.println();

		System.out.println("========================================");

		System.out.println(title);

		System.out.println("========================================");

	}

	// ========================================
	// IMPORT AND DISPLAY REAL DESIGN
	// ========================================

	private static YosysDesign importAndDisplay(

			YosysNetlistImporter importer,

			Path directory,

			String moduleName)

			throws IOException {

		Path file = directory.resolve(

				moduleName + ".json"

		);

		System.out.println("File: " + file);

		long startTime = System.nanoTime();

		YosysDesign design = importer.importNetlist(

				file,

				moduleName

		);

		long endTime = System.nanoTime();

		double elapsedMilliseconds =

				(endTime - startTime) / 1_000_000.0;

		design.displaySummary();

		System.out.printf(

				"Import execution time: %.3f ms%n",

				elapsedMilliseconds

		);

		require(

				design.isConnectivityBuilt(),

				"Connectivity must be constructed"

		);

		require(

				design.getModuleName().equals(moduleName),

				"Imported module name mismatch"

		);

		require(

				design.getCellCount() > 0,

				"Expected synthesized logic cells"

		);

		return design;

	}

	// ========================================
	// TEST 1: SIMPLE AND
	// ========================================

	private static void testSimpleAnd(

			YosysNetlistImporter importer,

			Path directory)

			throws IOException {

		printTestHeader("TEST 1: REAL SIMPLE AND IMPORT");

		YosysDesign design = importAndDisplay(

				importer,

				directory,

				"simple_and"

		);

		require(

				design.getCellCount() == 1,

				"Expected one AND cell"

		);

		require(

				design.getPortCount() == 3,

				"Expected three external ports"

		);

		require(

				design.getConnectedSignalCount() == 3,

				"Expected three connected signal IDs"

		);

		require(

				design.getTotalEndpointCount() == 6,

				"Expected six endpoints"

		);

		require(

				design.getGateDistribution().equals(Map.of("$_AND_", 1)),

				"AND gate distribution mismatch"

		);

		require(

				design.validateDesign().isValid(),

				"AND design validation failed"

		);

		System.out.println("TEST 1 PASSED");

	}

	// ========================================
	// TEST 2: HALF ADDER
	// ========================================

	private static void testHalfAdder(

			YosysNetlistImporter importer,

			Path directory)

			throws IOException {

		printTestHeader("TEST 2: REAL HALF ADDER IMPORT");

		YosysDesign design = importAndDisplay(

				importer,

				directory,

				"half_adder"

		);

		require(

				design.getCellCount() == 2,

				"Expected two half adder cells"

		);

		require(

				design.getPortCount() == 4,

				"Expected four external ports"

		);

		require(

				design.getConnectedSignalCount() == 4,

				"Expected four connected signals"

		);

		require(

				design.getTotalEndpointCount() == 10,

				"Expected ten endpoints"

		);

		require(

				design.getMaxFanOut() == 2,

				"Expected maximum fan-out of two"

		);

		require(

				design.getGateDistribution().equals(

						Map.of(

								"$_AND_", 1,

								"$_XOR_", 1

						)

				),

				"Half adder gate distribution mismatch"

		);

		require(

				design.validateDesign().isValid(),

				"Half adder validation failed"

		);

		System.out.println("TEST 2 PASSED");

	}

	// ========================================
	// TEST 3: FULL ADDER
	// ========================================

	private static void testFullAdder(

			YosysNetlistImporter importer,

			Path directory)

			throws IOException {

		printTestHeader("TEST 3: REAL FULL ADDER IMPORT");

		YosysDesign design = importAndDisplay(

				importer,

				directory,

				"full_adder"

		);

		require(

				design.getPortCount() == 5,

				"Expected five external ports"

		);

		require(

				design.getInputBitCount() == 3,

				"Expected three input bits"

		);

		require(

				design.getOutputBitCount() == 2,

				"Expected two output bits"

		);

		require(

				design.getMetadataCellCount() == 0,

				"Unexpected full adder metadata"

		);

		require(

				design.validateDesign().isValid(),

				"Full adder validation failed"

		);

		System.out.println(

				"Actual synthesized cell count: "

						+ design.getCellCount()

		);

		System.out.println("TEST 3 PASSED");

	}

	// ========================================
	// TEST 4: RIPPLE CARRY ADDER
	// ========================================

	private static void testRippleCarryAdder(

			YosysNetlistImporter importer,

			Path directory)

			throws IOException {

		printTestHeader(

				"TEST 4: REAL RIPPLE CARRY ADDER IMPORT"

		);

		YosysDesign design = importAndDisplay(

				importer,

				directory,

				"ripple_carry_adder"

		);

		require(

				design.getTotalReportedCellCount() == 24,

				"Expected 24 reported cells"

		);

		require(

				design.getCellCount() == 20,

				"Expected 20 logic cells"

		);

		require(

				design.getMetadataCellCount() == 4,

				"Expected four metadata cells"

		);

		require(

				design.getPortCount() == 5,

				"Expected five external ports"

		);

		require(

				design.getInputBitCount() == 9,

				"Expected nine input bits"

		);

		require(

				design.getOutputBitCount() == 5,

				"Expected five output bits"

		);

		require(

				design.getGateDistribution().equals(

						Map.of(

								"$_NAND_", 12,

								"$_XOR_", 8

						)

				),

				"Ripple carry gate distribution mismatch"

		);

		require(

				design.validateDesign().isValid(),

				"Ripple carry design validation failed"

		);

		System.out.println(

				"Metadata filtering: VERIFIED"

		);

		System.out.println("TEST 4 PASSED");

	}

	// ========================================
	// TEST 5: REAL 4-BIT ALU
	// ========================================

	private static void testAlu(

			YosysNetlistImporter importer,

			Path directory)

			throws IOException {

		printTestHeader(

				"TEST 5: REAL 4-BIT ALU IMPORT"

		);

		YosysDesign design = importAndDisplay(

				importer,

				directory,

				"alu_4bit"

		);

		Map<String, Integer> expectedGates = Map.of(

				"$_ANDNOT_", 11,

				"$_AND_", 32,

				"$_NAND_", 45,

				"$_NOR_", 4,

				"$_ORNOT_", 8,

				"$_OR_", 13,

				"$_XNOR_", 3,

				"$_XOR_", 3

		);

		require(

				design.getTotalReportedCellCount() == 119,

				"Expected 119 reported cells"

		);

		require(

				design.getCellCount() == 119,

				"Expected 119 logic cells"

		);

		require(

				design.getMetadataCellCount() == 0,

				"Expected zero metadata cells"

		);

		require(

				design.getPortCount() == 7,

				"Expected seven external ports"

		);

		require(

				design.getInputPortCount() == 3,

				"Expected three input ports"

		);

		require(

				design.getOutputPortCount() == 4,

				"Expected four output ports"

		);

		require(

				design.getInputBitCount() == 11,

				"Expected eleven input bits"

		);

		require(

				design.getOutputBitCount() == 7,

				"Expected seven output bits"

		);

		require(

				design.getInoutBitCount() == 0,

				"Expected zero inout bits"

		);

		require(

				design.getTotalPortBits() == 18,

				"Expected eighteen total port bits"

		);

		require(

				design.getNamedSignalCount() == 119,

				"Expected 119 named signals"

		);

		require(

				design.getConnectedSignalCount() == 130,

				"Expected 130 connected signal IDs"

		);

		require(

				design.getUniqueCellTypeCount() == 8,

				"Expected eight unique cell types"

		);

		require(

				design.getGateDistribution().equals(expectedGates),

				"ALU gate distribution mismatch"

		);

		require(

				design.validateDesign().isValid(),

				"ALU connectivity validation failed"

		);

		System.out.println();

		System.out.println(

				"ALU REFERENCE COMPARISON"

		);

		System.out.println(

				"----------------------------------------"

		);

		System.out.println(

				"119 logic cells: MATCHED"

		);

		System.out.println(

				"130 connected signal IDs: MATCHED"

		);

		System.out.println(

				"119 named signals: MATCHED"

		);

		System.out.println(

				"7 external ports: MATCHED"

		);

		System.out.println(

				"18 external port bits: MATCHED"

		);

		System.out.println(

				"8 gate types: MATCHED"

		);

		System.out.println(

				"Complete gate distribution: MATCHED"

		);

		System.out.println(

				"Python and Gson reference: MATCHED"

		);

		System.out.println(

				"Real ALU connectivity: VERIFIED"

		);

		System.out.println("TEST 5 PASSED");

	}

	// ========================================
	// TEST 6: AUTOMATIC MODULE SELECTION
	// ========================================

	private static void testAutomaticSelection(

			YosysNetlistImporter importer,

			Path directory)

			throws IOException {

		printTestHeader(

				"TEST 6: AUTOMATIC MODULE SELECTION"

		);

		YosysDesign design = importer.importNetlist(

				directory.resolve("alu_4bit.json")

		);

		require(

				design.getModuleName().equals("alu_4bit"),

				"Automatic module selection failed"

		);

		require(

				design.getCellCount() == 119,

				"Automatic import cell count mismatch"

		);

		// Test a multi-module JSON document

		String multiModuleJson = """

				{
				    "modules": {
				        "helper": {
				            "ports": {},
				            "cells": {}
				        },
				        "main_module": {
				            "attributes": {
				                "top": "00000001"
				            },
				            "ports": {},
				            "cells": {}
				        }
				    }
				}

				""";

		YosysDesign topDesign = importer.importFromReader(

				new java.io.StringReader(multiModuleJson),

				null

		);

		require(

				topDesign.getModuleName().equals("main_module"),

				"Top attribute selection failed"

		);

		YosysDesign helperDesign = importer.importFromReader(

				new java.io.StringReader(multiModuleJson),

				"helper"

		);

		require(

				helperDesign.getModuleName().equals("helper"),

				"Explicit module selection failed"

		);

		System.out.println(

				"Single module selection: VERIFIED"

		);

		System.out.println(

				"Top attribute selection: VERIFIED"

		);

		System.out.println(

				"Explicit module selection: VERIFIED"

		);

		System.out.println("TEST 6 PASSED");

	}

	// ========================================
	// TEST 7: CONSTANTS AND BUS ALIASES
	// ========================================

	private static void testConstantsAndAliases(

			YosysNetlistImporter importer)

			throws IOException {

		printTestHeader(

				"TEST 7: CONSTANTS AND BUS ALIASES"

		);

		String json = """

				{
				    "modules": {
				        "bus_test": {
				            "ports": {
				                "data": {
				                    "direction": "input",
				                    "offset": 4,
				                    "upto": 1,
				                    "signed": 1,
				                    "bits": [20, 21]
				                },
				                "constant_out": {
				                    "direction": "output",
				                    "bits": ["0", "1", "x", "z"]
				                }
				            },
				            "cells": {},
				            "netnames": {
				                "data": {
				                    "offset": 4,
				                    "upto": 1,
				                    "bits": [20, 21]
				                },
				                "internal_data": {
				                    "bits": [20, 21]
				                }
				            }
				        }
				    }
				}

				""";

		YosysDesign design = importer.importFromReader(

				new java.io.StringReader(json),

				"bus_test"

		);

		YosysPort data = design.getPorts().get("data");

		require(

				data.getOffset() == 4,

				"Offset was not preserved"

		);

		require(

				data.isUpto(),

				"Ascending property was not preserved"

		);

		require(

				data.isSigned(),

				"Signed property was not preserved"

		);

		require(

				data.getVerilogIndex(0) == 5,

				"Ascending first bit index mismatch"

		);

		require(

				data.getVerilogIndex(1) == 4,

				"Ascending second bit index mismatch"

		);

		require(

				design.getConstantNetCount() == 4,

				"Expected four constant groups"

		);

		require(

				design.getConnectedSignalCount() == 2,

				"Expected two numeric signal IDs"

		);

		require(

				design.findSignalNet(20)

						.orElseThrow()

						.getAliases()

						.contains("data[5]"),

				"Ascending bus alias missing"

		);

		require(

				design.findSignalNet(21)

						.orElseThrow()

						.getAliases()

						.contains("data[4]"),

				"Ascending bus alias missing"

		);

		require(

				design.findSignalNet(20)

						.orElseThrow()

						.getAliases()

						.contains("internal_data[0]"),

				"Named signal alias missing"

		);

		System.out.println(

				"Offset preservation: VERIFIED"

		);

		System.out.println(

				"Ascending bit ordering: VERIFIED"

		);

		System.out.println(

				"Signed port property: VERIFIED"

		);

		System.out.println(

				"Constants 0, 1, x, z: VERIFIED"

		);

		System.out.println(

				"Declared bus aliases: VERIFIED"

		);

		System.out.println("TEST 7 PASSED");

	}

	// ========================================
	// TEST 8: EXCEPTION HANDLING
	// ========================================

	private static void testExceptionHandling(

			YosysNetlistImporter importer,

			Path directory)

			throws IOException {

		printTestHeader(

				"TEST 8: EXCEPTION HANDLING"

		);

		boolean rejected = false;

		// Missing module

		try {

			importer.importNetlist(

					directory.resolve("alu_4bit.json"),

					"nonexistent_module"

			);

		} catch (NetlistImportException e) {

			rejected = true;

			System.out.println(

					"Missing module rejected"

			);

		}

		require(

				rejected,

				"Missing module was not rejected"

		);

		// Invalid JSON root

		rejected = false;

		try {

			importer.importFromReader(

					new java.io.StringReader("[]"),

					null

			);

		} catch (NetlistImportException e) {

			rejected = true;

			System.out.println(

					"Invalid JSON root rejected"

			);

		}

		require(

				rejected,

				"Invalid JSON root was not rejected"

		);

		// Missing modules object

		rejected = false;

		try {

			importer.importFromReader(

					new java.io.StringReader("{}"),

					null

			);

		} catch (NetlistImportException e) {

			rejected = true;

			System.out.println(

					"Missing modules object rejected"

			);

		}

		require(

				rejected,

				"Missing modules object was not rejected"

		);

		// Ambiguous module selection

		rejected = false;

		try {

			importer.importFromReader(

					new java.io.StringReader(

							"""
									{
									    "modules": {
									        "module_a": {},
									        "module_b": {}
									    }
									}
									"""

					),

					null

			);

		} catch (NetlistImportException e) {

			rejected = true;

			System.out.println(

					"Ambiguous module selection rejected"

			);

		}

		require(

				rejected,

				"Ambiguous module selection was accepted"

		);

		// Invalid constant

		rejected = false;

		try {

			importer.importFromReader(

					new java.io.StringReader(

							"""
									{
									    "modules": {
									        "bad_module": {
									            "ports": {
									                "a": {
									                    "direction": "input",
									                    "bits": ["invalid"]
									                }
									            },
									            "cells": {}
									        }
									    }
									}
									"""

					),

					null

			);

		} catch (NetlistImportException e) {

			rejected = true;

			System.out.println(

					"Invalid constant rejected"

			);

		}

		require(

				rejected,

				"Invalid constant was accepted"

		);

		// Fractional signal ID

		rejected = false;

		try {

			importer.importFromReader(

					new java.io.StringReader(

							"""
									{
									    "modules": {
									        "bad_module": {
									            "ports": {
									                "a": {
									                    "direction": "input",
									                    "bits": [2.5]
									                }
									            },
									            "cells": {}
									        }
									    }
									}
									"""

					),

					null

			);

		} catch (NetlistImportException e) {

			rejected = true;

			System.out.println(

					"Fractional signal ID rejected"

			);

		}

		require(

				rejected,

				"Fractional signal ID was accepted"

		);

		System.out.println("TEST 8 PASSED");

	}

	// ========================================
	// MAIN TEST PROGRAM
	// ========================================

	public static void main(String[] args) {

		System.out.println(

				"========================================"

		);

		System.out.println(

				"SILICONROUTE V12 - YOSYS NETLIST IMPORTER"

		);

		System.out.println(

				"========================================"

		);

		Path directory = Path.of(

				System.getProperty("user.home"),

				"Documents",

				"SiliconRoute_EDA"

		);

		System.out.println(

				"Netlist directory: " + directory

		);

		YosysNetlistImporter importer = new YosysNetlistImporter();

		try {

			testSimpleAnd(importer, directory);

			testHalfAdder(importer, directory);

			testFullAdder(importer, directory);

			testRippleCarryAdder(importer, directory);

			testAlu(importer, directory);

			testAutomaticSelection(importer, directory);

			testConstantsAndAliases(importer);

			testExceptionHandling(importer, directory);

			System.out.println();

			System.out.println(

					"========================================"

			);

			System.out.println(

					"ALL 8 YOSYS IMPORTER TESTS PASSED!"

			);

			System.out.println(

					"ALL 5 REAL NETLISTS IMPORTED SUCCESSFULLY!"

			);

			System.out.println(

					"YOSYS NETLIST IMPORTER READY"

			);

			System.out.println(

					"========================================"

			);

		} catch (IOException | RuntimeException e) {

			System.err.println();

			System.err.println(

					"IMPORTER TEST FAILED"

			);

			System.err.println(

					"Reason: " + e.getMessage()

			);

			e.printStackTrace();

		}

	}

}