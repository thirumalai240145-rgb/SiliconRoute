package com.siliconroute.eda;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import com.siliconroute.eda.YosysCell.BitRef;

import java.io.IOException;
import java.io.Reader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

public class NetlistImportTest {

    // ========================================
    // CONFIGURATION
    // ========================================

    private static final int WARMUP_ITERATIONS = 5;

    private static final int MEASURED_ITERATIONS = 20;

    private static final Path DIRECTORY = Path.of(

        System.getProperty("user.home"),

        "Documents",

        "SiliconRoute_EDA"

    );

    private static final String[] MODULES = {

        "simple_and",

        "half_adder",

        "full_adder",

        "ripple_carry_adder",

        "alu_4bit"

    };

    // ========================================
    // EXPECTED REFERENCE STATISTICS
    // ========================================

    private record Reference(

        int cells,

        int metadata,

        int ports,

        int inputBits,

        int outputBits,

        int namedSignals,

        int signals,

        int endpoints,

        int drivers,

        int sinks,

        int maxFanOut

    ) {}

    private static final Map<String, Reference>
        REFERENCES = Map.of(

        "simple_and",

        new Reference(
            1, 0, 3, 2, 1,
            3, 3, 6, 3, 3, 1
        ),

        "half_adder",

        new Reference(
            2, 0, 4, 2, 2,
            4, 4, 10, 4, 6, 2
        ),

        "full_adder",

        new Reference(
            5, 0, 5, 3, 2,
            8, 8, 20, 8, 12, 2
        ),

        "ripple_carry_adder",

        new Reference(
            20, 4, 5, 9, 5,
            34, 29, 74, 29, 45, 2
        ),

        "alu_4bit",

        new Reference(
            119, 0, 7, 11, 7,
            119, 130, 375, 130, 245, 9
        )

    );

    // ========================================
    // EXPECTED GATE DISTRIBUTIONS
    // ========================================

    private static final Map<String,
        Map<String, Integer>> EXPECTED_GATES =

        Map.of(

            "simple_and",

            Map.of("$_AND_", 1),

            "half_adder",

            Map.of(
                "$_AND_", 1,
                "$_XOR_", 1
            ),

            "full_adder",

            Map.of(
                "$_NAND_", 3,
                "$_XOR_", 2
            ),

            "ripple_carry_adder",

            Map.of(
                "$_NAND_", 12,
                "$_XOR_", 8
            ),

            "alu_4bit",

            Map.of(
                "$_ANDNOT_", 11,
                "$_AND_", 32,
                "$_NAND_", 45,
                "$_NOR_", 4,
                "$_ORNOT_", 8,
                "$_OR_", 13,
                "$_XNOR_", 3,
                "$_XOR_", 3
            )

        );

    // ========================================
    // INDEPENDENT ENDPOINT MODEL
    // ========================================

    private record Endpoint(

        String ownerType,

        String owner,

        String pin,

        int position,

        int declaredIndex,

        String role,

        String bit

    ) {

        public String description() {

            if (ownerType.equals("PORT")) {

                return "PORT "
                    + owner
                    + "["
                    + declaredIndex
                    + "]";

            }

            return "CELL "
                + owner
                + "."
                + pin
                + "["
                + position
                + "]";

        }

    }

    // ========================================
    // INDEPENDENT NUMERIC NET MODEL
    // ========================================

    private static class AuditNet {

        private final int signalId;

        private final List<Endpoint> endpoints =
            new ArrayList<>();

        private AuditNet(int signalId) {

            this.signalId = signalId;

        }

        private int countRole(String role) {

            int count = 0;

            for (Endpoint endpoint : endpoints) {

                if (endpoint.role().equals(role)) {

                    count++;

                }

            }

            return count;

        }

        private int fanOut() {

            return countRole("SINK");

        }

        private int driverCount() {

            return countRole("DRIVER");

        }

    }

    // ========================================
    // INDEPENDENT JSON AUDIT MODEL
    // ========================================

    private static class Audit {

        private int cellCount;

        private int metadataCount;

        private int portCount;

        private int inputBits;

        private int outputBits;

        private int namedSignalCount;

        private final Map<String, Integer>
            gateDistribution = new TreeMap<>();

        private final Map<Integer, AuditNet>
            signalNets = new TreeMap<>();

        private final Map<String, List<Endpoint>>
            constantGroups = new TreeMap<>();

        private final Map<Integer, List<String>>
            aliases = new TreeMap<>();

        private final List<Endpoint>
            allEndpoints = new ArrayList<>();

        private void addEndpoint(Endpoint endpoint) {

            allEndpoints.add(endpoint);

            String bit = endpoint.bit();

            if (bit.startsWith("S:")) {

                int id = Integer.parseInt(
                    bit.substring(2)
                );

                AuditNet net =
                    signalNets.computeIfAbsent(

                        id,

                        AuditNet::new

                    );

                net.endpoints.add(endpoint);

            } else {

                constantGroups

                    .computeIfAbsent(

                        bit,

                        key -> new ArrayList<>()

                    )

                    .add(endpoint);

            }

        }

        private int countRole(String role) {

            int count = 0;

            for (Endpoint endpoint : allEndpoints) {

                if (endpoint.role().equals(role)) {

                    count++;

                }

            }

            return count;

        }

        private int totalFanOut() {

            int total = 0;

            for (AuditNet net : signalNets.values()) {

                total += net.fanOut();

            }

            return total;

        }

        private int maxFanOut() {

            int max = 0;

            for (AuditNet net : signalNets.values()) {

                max = Math.max(
                    max,
                    net.fanOut()
                );

            }

            return max;

        }

        private double averageFanOut() {

            if (signalNets.isEmpty()) {

                return 0.0;

            }

            return (double) totalFanOut()
                / signalNets.size();

        }

    }

    // ========================================
    // BENCHMARK RESULT MODEL
    // ========================================

    private record PerformanceResult(

        String module,

        int cells,

        double minimum,

        double maximum,

        double average,

        double median

    ) {}

    // ========================================
    // ASSERTION HELPER
    // ========================================

    private static void require(

        boolean condition,

        String message

    ) {

        if (!condition) {

            throw new IllegalStateException(

                "VERIFICATION FAILED: " + message

            );

        }

    }

    private static void checkEquals(

        Object expected,

        Object actual,

        String label

    ) {

        require(

            java.util.Objects.equals(
                expected,
                actual
            ),

            label
                + " | Expected: "
                + expected
                + " | Actual: "
                + actual

        );

    }

    // ========================================
    // PRINT SECTION HEADER
    // ========================================

    private static void header(String title) {

        System.out.println();

        System.out.println(
            "========================================"
        );

        System.out.println(title);

        System.out.println(
            "========================================"
        );

    }

    // ========================================
    // READ ORIGINAL JSON MODULE
    // ========================================

    private static JsonObject readModule(

        Path file,

        String moduleName

    ) throws IOException {

        try (

            Reader reader =
                Files.newBufferedReader(

                    file,

                    StandardCharsets.UTF_8

                )

        ) {

            JsonObject root =
                JsonParser.parseReader(reader)
                          .getAsJsonObject();

            JsonObject modules =
                root.getAsJsonObject("modules");

            require(

                modules.has(moduleName),

                "JSON module missing: " + moduleName

            );

            return modules.getAsJsonObject(
                moduleName
            );

        }

    }

    // ========================================
    // INDEPENDENT BIT CONVERSION
    // ========================================

    private static String jsonBit(

        JsonElement element

    ) {

        require(

            element.isJsonPrimitive(),

            "Invalid JSON bit: " + element

        );

        JsonPrimitive primitive =
            element.getAsJsonPrimitive();

        if (primitive.isNumber()) {

            int id = primitive

                .getAsBigDecimal()

                .intValueExact();

            require(

                id >= 0,

                "Negative signal ID"

            );

            return "S:" + id;

        }

        if (primitive.isString()) {

            String value =
                primitive.getAsString();

            require(

                List.of("0", "1", "x", "z")
                    .contains(value),

                "Invalid constant: " + value

            );

            return "C:" + value;

        }

        throw new IllegalArgumentException(

            "Unsupported bit: " + element

        );

    }

    // ========================================
    // CONVERT IMPORTED BITREF FOR COMPARISON
    // ========================================

    private static String modelBit(BitRef bit) {

        if (bit.isSignal()) {

            return "S:" + bit.getSignalId();

        }

        return "C:" + bit.getConstant();

    }

    // ========================================
    // CONVERT BIT LISTS
    // ========================================

    private static List<String> jsonBits(

        JsonArray array

    ) {

        List<String> result =
            new ArrayList<>();

        for (JsonElement element : array) {

            result.add(jsonBit(element));

        }

        return result;

    }

    private static List<String> modelBits(

        List<BitRef> bits

    ) {

        List<String> result =
            new ArrayList<>();

        for (BitRef bit : bits) {

            result.add(modelBit(bit));

        }

        return result;

    }

    // ========================================
    // READ OPTIONAL OFFSET
    // ========================================

    private static int offset(JsonObject object) {

        return object.has("offset")

            ? object.get("offset").getAsInt()

            : 0;

    }

    // ========================================
    // READ OPTIONAL FLAG
    // ========================================

    private static boolean flag(

        JsonObject object,

        String name

    ) {

        if (!object.has(name)) {

            return false;

        }

        String value =
            object.get(name).getAsString();

        return value.equals("true")

            || value.matches("0*1");

    }

    // ========================================
    // CALCULATE DECLARED BIT INDEX
    // ========================================

    private static int declaredIndex(

        JsonObject object,

        int width,

        int position

    ) {

        int offset = offset(object);

        if (flag(object, "upto")) {

            return offset + width - 1 - position;

        }

        return offset + position;

    }

    // ========================================
    // INDEPENDENT ROLE CALCULATION
    // ========================================

    private static String role(

        boolean externalPort,

        String direction

    ) {

        return switch (direction) {

            case "input" ->

                externalPort ? "DRIVER" : "SINK";

            case "output" ->

                externalPort ? "SINK" : "DRIVER";

            case "inout" -> "BIDIRECTIONAL";

            default -> "UNKNOWN";

        };

    }

    // ========================================
    // AUDIT EXTERNAL PORTS DIRECTLY FROM JSON
    // ========================================

    private static void auditPorts(

        JsonObject module,

        Audit audit

    ) {

        JsonObject ports =
            module.getAsJsonObject("ports");

        audit.portCount = ports.size();

        for (var entry : ports.entrySet()) {

            String name = entry.getKey();

            JsonObject port =
                entry.getValue().getAsJsonObject();

            String direction =
                port.get("direction").getAsString();

            JsonArray bits =
                port.getAsJsonArray("bits");

            if (direction.equals("input")) {

                audit.inputBits += bits.size();

            } else if (direction.equals("output")) {

                audit.outputBits += bits.size();

            }

            for (int i = 0; i < bits.size(); i++) {

                Endpoint endpoint = new Endpoint(

                    "PORT",

                    name,

                    "",

                    i,

                    declaredIndex(
                        port,
                        bits.size(),
                        i
                    ),

                    role(true, direction),

                    jsonBit(bits.get(i))

                );

                audit.addEndpoint(endpoint);

            }

        }

    }

    // ========================================
    // AUDIT INTERNAL CELLS DIRECTLY FROM JSON
    // ========================================

    private static void auditCells(

        JsonObject module,

        Audit audit

    ) {

        JsonObject cells =
            module.getAsJsonObject("cells");

        for (var entry : cells.entrySet()) {

            String name = entry.getKey();

            JsonObject cell =
                entry.getValue().getAsJsonObject();

            String type =
                cell.get("type").getAsString();

            if (type.equals("$scopeinfo")) {

                audit.metadataCount++;

                continue;

            }

            audit.cellCount++;

            audit.gateDistribution.merge(

                type,

                1,

                Integer::sum

            );

            JsonObject directions =
                cell.has("port_directions")

                ? cell.getAsJsonObject(
                    "port_directions"
                  )

                : new JsonObject();

            JsonObject connections =
                cell.getAsJsonObject(
                    "connections"
                );

            for (var pin : connections.entrySet()) {

                String pinName = pin.getKey();

                String direction =
                    directions.has(pinName)

                    ? directions.get(pinName)
                                .getAsString()

                    : "unknown";

                JsonArray bits =
                    pin.getValue().getAsJsonArray();

                for (int i = 0; i < bits.size(); i++) {

                    Endpoint endpoint =
                        new Endpoint(

                            "CELL",

                            name,

                            pinName,

                            i,

                            i,

                            role(false, direction),

                            jsonBit(bits.get(i))

                        );

                    audit.addEndpoint(endpoint);

                }

            }

        }

    }

    // ========================================
    // AUDIT SIGNAL ALIASES
    // ========================================

    private static void auditAliases(

        JsonObject module,

        Audit audit

    ) {

        JsonObject netnames =
            module.has("netnames")

            ? module.getAsJsonObject("netnames")

            : new JsonObject();

        audit.namedSignalCount = netnames.size();

        for (var entry : netnames.entrySet()) {

            String name = entry.getKey();

            JsonObject net =
                entry.getValue().getAsJsonObject();

            JsonArray bits =
                net.getAsJsonArray("bits");

            for (int i = 0; i < bits.size(); i++) {

                String bit = jsonBit(bits.get(i));

                if (!bit.startsWith("S:")) {

                    continue;

                }

                int signalId = Integer.parseInt(

                    bit.substring(2)

                );

                int index = declaredIndex(

                    net,

                    bits.size(),

                    i

                );

                String alias;

                if (bits.size() == 1

                    && offset(net) == 0

                    && !flag(net, "upto")) {

                    alias = name;

                } else {

                    alias = name + "[" + index + "]";

                }

                audit.aliases

                    .computeIfAbsent(

                        signalId,

                        key -> new ArrayList<>()

                    )

                    .add(alias);

            }

        }

    }

    // ========================================
    // BUILD INDEPENDENT AUDIT
    // ========================================

    private static Audit auditJson(

        JsonObject module

    ) {

        Audit audit = new Audit();

        auditPorts(module, audit);

        auditCells(module, audit);

        auditAliases(module, audit);

        return audit;

    }

    // ========================================
    // VERIFY EVERY EXTERNAL PORT
    // ========================================

    private static void verifyPorts(

        JsonObject module,

        YosysDesign design

    ) {

        JsonObject ports =
            module.getAsJsonObject("ports");

        checkEquals(

            ports.keySet(),

            design.getPorts().keySet(),

            "External port names"

        );

        for (var entry : ports.entrySet()) {

            String name = entry.getKey();

            JsonObject jsonPort =
                entry.getValue().getAsJsonObject();

            YosysPort modelPort =
                design.getPorts().get(name);

            checkEquals(

                name,

                modelPort.getName(),

                "Port name"

            );

            checkEquals(

                jsonPort.get("direction")
                        .getAsString(),

                modelPort.getDirection(),

                name + " direction"

            );

            JsonArray bits =
                jsonPort.getAsJsonArray("bits");

            checkEquals(

                jsonBits(bits),

                modelBits(modelPort.getBits()),

                name + " bit connections"

            );

            checkEquals(

                bits.size(),

                modelPort.getWidth(),

                name + " width"

            );

            checkEquals(

                offset(jsonPort),

                modelPort.getOffset(),

                name + " offset"

            );

            checkEquals(

                flag(jsonPort, "upto"),

                modelPort.isUpto(),

                name + " upto"

            );

            checkEquals(

                flag(jsonPort, "signed"),

                modelPort.isSigned(),

                name + " signed"

            );

            for (int i = 0; i < bits.size(); i++) {

                checkEquals(

                    declaredIndex(
                        jsonPort,
                        bits.size(),
                        i
                    ),

                    modelPort.getVerilogIndex(i),

                    name + " declared index " + i

                );

            }

        }

        System.out.println(

            "Every external port verified: PASSED"

        );

    }

    // ========================================
    // VERIFY EVERY LOGIC CELL AND PIN
    // ========================================

    private static void verifyCells(

        JsonObject module,

        YosysDesign design

    ) {

        JsonObject cells =
            module.getAsJsonObject("cells");

        int checkedCells = 0;

        int checkedPins = 0;

        for (var entry : cells.entrySet()) {

            String name = entry.getKey();

            JsonObject jsonCell =
                entry.getValue().getAsJsonObject();

            String type =
                jsonCell.get("type").getAsString();

            if (type.equals("$scopeinfo")) {

                continue;

            }

            YosysCell modelCell =
                design.getCells().get(name);

            require(

                modelCell != null,

                "Missing imported cell: " + name

            );

            checkEquals(

                name,

                modelCell.getName(),

                "Cell name"

            );

            checkEquals(

                type,

                modelCell.getType(),

                name + " gate type"

            );

            JsonObject directions =
                jsonCell.has("port_directions")

                ? jsonCell.getAsJsonObject(
                    "port_directions"
                  )

                : new JsonObject();

            JsonObject connections =
                jsonCell.getAsJsonObject(
                    "connections"
                );

            checkEquals(

                connections.keySet(),

                modelCell.getConnections()
                         .keySet(),

                name + " connection pin names"

            );

            Map<String, String> expectedDirections =
                new HashMap<>();

            for (var direction : directions.entrySet()) {

                expectedDirections.put(

                    direction.getKey(),

                    direction.getValue().getAsString()

                );

            }

            for (var pin : connections.entrySet()) {

                String pinName = pin.getKey();

                expectedDirections.putIfAbsent(

                    pinName,

                    "unknown"

                );

                checkEquals(

                    jsonBits(

                        pin.getValue()
                           .getAsJsonArray()

                    ),

                    modelBits(

                        modelCell.getPinConnection(
                            pinName
                        )

                    ),

                    name + "." + pinName
                        + " bit connections"

                );

                checkedPins++;

            }

            checkEquals(

                expectedDirections,

                modelCell.getPinDirections(),

                name + " pin directions"

            );

            checkedCells++;

        }

        checkEquals(

            checkedCells,

            design.getCells().size(),

            "Imported logic cell map size"

        );

        System.out.println(

            "Verified logic cells: " + checkedCells

        );

        System.out.println(

            "Verified cell pins: " + checkedPins

        );

        System.out.println(

            "Every cell and pin verified: PASSED"

        );

    }

    // ========================================
    // VERIFY EACH NUMERIC ELECTRICAL NET
    // ========================================

    private static void verifySignalNets(

        Audit audit,

        YosysDesign design

    ) {

        int verifiedNets = 0;

        for (AuditNet expected
                : audit.signalNets.values()) {

            int id = expected.signalId;

            YosysNet actual =

                design.findSignalNet(id)

                      .orElseThrow(

                          () -> new IllegalStateException(

                              "Missing signal net: " + id

                          )

                      );

            checkEquals(

                expected.driverCount(),

                actual.getDrivers().size(),

                "Signal " + id + " driver count"

            );

            checkEquals(

                expected.fanOut(),

                actual.getSinks().size(),

                "Signal " + id + " sink count"

            );

            checkEquals(

                expected.fanOut(),

                actual.getFanOut(),

                "Signal " + id + " fan-out"

            );

            checkEquals(

                expected.endpoints.size(),

                actual.getEndpoints().size(),

                "Signal " + id + " endpoint count"

            );

            // Verify actual endpoint identities

            List<Endpoint> importedEndpoints =
                new ArrayList<>();

            for (var endpoint : actual.getEndpoints()) {

                String type =
                    endpoint.type().toString();

                boolean external =
                    type.equals("PORT")
                    || type.equals("EXTERNAL_PORT");

                String direction =
                    endpoint.direction().toString()
                            .toLowerCase(Locale.ROOT);

                importedEndpoints.add(

                    new Endpoint(

                        external ? "PORT" : "CELL",

                        endpoint.ownerName(),

                        external ? "" : endpoint.pinName(),

                        endpoint.bitPosition(),

                        external

                            ? endpoint.declaredIndex()

                            : endpoint.bitPosition(),

                        role(external, direction),

                        modelBit(endpoint.bit())

                    )

                );

            }

            checkEquals(

                endpointFrequency(
                    expected.endpoints
                ),

                endpointFrequency(
                    importedEndpoints
                ),

                "Signal " + id
                    + " complete endpoint identities"

            );

            // Verify named signal aliases

            List<String> aliases =
                audit.aliases.getOrDefault(

                    id,

                    List.of()

                );

            require(

                actual.getAliases()
                      .containsAll(aliases),

                "Signal " + id
                    + " is missing expected aliases"

            );

            verifiedNets++;

        }

        System.out.println(

            "Verified numeric electrical nets: "

            + verifiedNets

        );

        System.out.println(

            "Per-net endpoint integrity: PASSED"

        );

        System.out.println(

            "Named signal alias verification: PASSED"

        );

    }

    // ========================================
    // ENDPOINT MULTISET COMPARISON
    // ========================================

    private static Map<Endpoint, Integer>
        endpointFrequency(

            List<Endpoint> endpoints

        ) {

        Map<Endpoint, Integer> frequency =
            new HashMap<>();

        for (Endpoint endpoint : endpoints) {

            frequency.merge(

                endpoint,

                1,

                Integer::sum

            );

        }

        return frequency;

    }

    // ========================================
    // VERIFY INDEPENDENT AUDIT STATISTICS
    // ========================================

    private static void verifyAudit(

        String moduleName,

        Audit audit,

        YosysDesign design

    ) {

        checkEquals(

            audit.cellCount,

            design.getCellCount(),

            "Logic cell count"

        );

        checkEquals(

            audit.metadataCount,

            design.getMetadataCellCount(),

            "Metadata cell count"

        );

        checkEquals(

            audit.cellCount + audit.metadataCount,

            design.getTotalReportedCellCount(),

            "Total reported cell count"

        );

        checkEquals(

            audit.portCount,

            design.getPortCount(),

            "External port count"

        );

        checkEquals(

            audit.inputBits,

            design.getInputBitCount(),

            "Input bit count"

        );

        checkEquals(

            audit.outputBits,

            design.getOutputBitCount(),

            "Output bit count"

        );

        checkEquals(

            audit.namedSignalCount,

            design.getNamedSignalCount(),

            "Named signal count"

        );

        checkEquals(

            audit.signalNets.size(),

            design.getConnectedSignalCount(),

            "Connected signal IDs"

        );

        checkEquals(

            audit.allEndpoints.size(),

            design.getTotalEndpointCount(),

            "Total endpoint count"

        );

        checkEquals(

            audit.constantGroups.size(),

            design.getConstantNetCount(),

            "Constant group count"

        );

        checkEquals(

            audit.maxFanOut(),

            design.getMaxFanOut(),

            "Maximum fan-out"

        );

        checkEquals(

            audit.gateDistribution,

            design.getGateDistribution(),

            "Independent gate distribution"

        );

        // These five reference designs have
        // no constant, inout or unknown endpoints.

        require(

            audit.constantGroups.isEmpty(),

            "Unexpected constants in " + moduleName

        );

        require(

            audit.countRole("UNKNOWN") == 0,

            "Unexpected unknown endpoints"

        );

        require(

            audit.countRole("BIDIRECTIONAL") == 0,

            "Unexpected bidirectional endpoints"

        );

        for (AuditNet net
                : audit.signalNets.values()) {

            require(

                net.driverCount() == 1,

                "Expected exactly one driver on signal "

                + net.signalId

            );

            require(

                net.fanOut() >= 1,

                "Expected at least one sink on signal "

                + net.signalId

            );

        }

        require(

            design.validateDesign().isValid(),

            "Imported design validation failed"

        );

        System.out.println(

            "Independent JSON statistics: PASSED"

        );

        System.out.println(

            "Single-driver connectivity: PASSED"

        );

        System.out.println(

            "Design validation: PASSED"

        );

    }

    // ========================================
    // VERIFY FIXED REFERENCE STATISTICS
    // ========================================

    private static void verifyReference(

        String moduleName,

        Audit audit

    ) {

        Reference reference =
            REFERENCES.get(moduleName);

        Reference actual = new Reference(

            audit.cellCount,

            audit.metadataCount,

            audit.portCount,

            audit.inputBits,

            audit.outputBits,

            audit.namedSignalCount,

            audit.signalNets.size(),

            audit.allEndpoints.size(),

            audit.countRole("DRIVER"),

            audit.countRole("SINK"),

            audit.maxFanOut()

        );

        checkEquals(

            reference,

            actual,

            moduleName + " reference statistics"

        );

        checkEquals(

            EXPECTED_GATES.get(moduleName),

            audit.gateDistribution,

            moduleName + " reference gate distribution"

        );

        System.out.println(

            "Previously verified reference: MATCHED"

        );

    }

    // ========================================
    // DISPLAY AUDIT SUMMARY
    // ========================================

    private static void displayAudit(

        String moduleName,

        Audit audit

    ) {

        header("INDEPENDENT HARDWARE AUDIT");

        System.out.println(

            "Module: " + moduleName

        );

        System.out.println(

            "Logic cells: " + audit.cellCount

        );

        System.out.println(

            "Metadata cells: " + audit.metadataCount

        );

        System.out.println(

            "External ports: " + audit.portCount

        );

        System.out.println(

            "Input bits: " + audit.inputBits

        );

        System.out.println(

            "Output bits: " + audit.outputBits

        );

        System.out.println(

            "Named signals: " + audit.namedSignalCount

        );

        System.out.println(

            "Connected signal IDs: "

            + audit.signalNets.size()

        );

        System.out.println(

            "Total endpoints: "

            + audit.allEndpoints.size()

        );

        System.out.println(

            "Driver endpoints: "

            + audit.countRole("DRIVER")

        );

        System.out.println(

            "Sink endpoints: "

            + audit.countRole("SINK")

        );

        System.out.println(

            "Total numeric fan-out: "

            + audit.totalFanOut()

        );

        System.out.printf(

            Locale.US,

            "Average fan-out: %.4f%n",

            audit.averageFanOut()

        );

        System.out.println(

            "Maximum fan-out: " + audit.maxFanOut()

        );

        System.out.println();

        System.out.println("GATE DISTRIBUTION");

        for (var gate
                : audit.gateDistribution.entrySet()) {

            System.out.println(

                gate.getKey()

                + " : "

                + gate.getValue()

            );

        }

    }

    // ========================================
    // SELECT DISPLAY NAME FOR SIGNAL
    // ========================================

    private static String signalName(

        Audit audit,

        int signalId

    ) {

        List<String> aliases =
            audit.aliases.getOrDefault(

                signalId,

                List.of()

            );

        if (aliases.isEmpty()) {

            return "signal_" + signalId;

        }

        // Prefer external port names.

        for (Endpoint endpoint
                : audit.signalNets.get(signalId)
                                  .endpoints) {

            if (endpoint.ownerType().equals("PORT")) {

                String indexed = endpoint.owner()

                    + "["

                    + endpoint.declaredIndex()

                    + "]";

                if (aliases.contains(indexed)) {

                    return indexed;

                }

                if (aliases.contains(endpoint.owner())) {

                    return endpoint.owner();

                }

            }

        }

        return aliases.stream()

            .min(

                Comparator.comparingInt(String::length)

                    .thenComparing(

                        Comparator.naturalOrder()

                    )

            )

            .orElse("signal_" + signalId);

    }

    // ========================================
    // DISPLAY TOP TEN HIGH FAN-OUT NETS
    // ========================================

    private static void displayFanOutRanking(

        Audit audit

    ) {

        header("TOP 10 HIGH FAN-OUT NETS");

        List<AuditNet> ranked =
            new ArrayList<>(

                audit.signalNets.values()

            );

        ranked.sort(

            Comparator.comparingInt(

                AuditNet::fanOut

            )

            .reversed()

            .thenComparingInt(

                net -> net.signalId

            )

        );

        System.out.printf(

            "%-6s %-12s %-12s %s%n",

            "Rank",

            "Signal ID",

            "Fan-out",

            "Signal name"

        );

        int limit = Math.min(10, ranked.size());

        for (int i = 0; i < limit; i++) {

            AuditNet net = ranked.get(i);

            System.out.printf(

                "%-6d %-12d %-12d %s%n",

                i + 1,

                net.signalId,

                net.fanOut(),

                signalName(audit, net.signalId)

            );

        }

    }

    // ========================================
    // DISPLAY COMPLETE SIGNAL ENDPOINTS
    // ========================================

    private static void inspectSignal(

        Audit audit,

        int signalId

    ) {

        AuditNet net =
            audit.signalNets.get(signalId);

        require(

            net != null,

            "Cannot inspect missing signal "

            + signalId

        );

        header("DETAILED SIGNAL INSPECTION");

        System.out.println(

            "Signal ID: " + signalId

        );

        System.out.println(

            "Signal name: "

            + signalName(audit, signalId)

        );

        System.out.println(

            "Aliases: "

            + audit.aliases.getOrDefault(

                signalId,

                List.of()

            )

        );

        System.out.println(

            "Driver count: " + net.driverCount()

        );

        System.out.println(

            "Sink count: " + net.fanOut()

        );

        System.out.println(

            "Total endpoints: "

            + net.endpoints.size()

        );

        System.out.println();

        System.out.println("DRIVER ENDPOINTS");

        for (Endpoint endpoint : net.endpoints) {

            if (endpoint.role().equals("DRIVER")) {

                System.out.println(

                    "  -> " + endpoint.description()

                );

            }

        }

        System.out.println();

        System.out.println("SINK ENDPOINTS");

        int number = 1;

        for (Endpoint endpoint : net.endpoints) {

            if (endpoint.role().equals("SINK")) {

                System.out.println(

                    "  "

                    + number++

                    + ". "

                    + endpoint.description()

                );

            }

        }

    }

    // ========================================
    // VERIFY COMPLETE REAL HARDWARE DESIGN
    // ========================================

    private static void testDesign(

        YosysNetlistImporter importer,

        String moduleName

    ) throws IOException {

        header("VERIFYING: " + moduleName);

        Path file = DIRECTORY.resolve(

            moduleName + ".json"

        );

        JsonObject module = readModule(

            file,

            moduleName

        );

        Audit audit = auditJson(module);

        YosysDesign design =
            importer.importNetlist(

                file,

                moduleName

            );

        verifyPorts(module, design);

        verifyCells(module, design);

        verifySignalNets(audit, design);

        verifyAudit(moduleName, audit, design);

        verifyReference(moduleName, audit);

        displayAudit(moduleName, audit);

        if (moduleName.equals("alu_4bit")) {

            displayFanOutRanking(audit);

            AuditNet opcode =
                audit.signalNets.get(12);

            require(

                opcode != null,

                "Missing opcode signal 12"

            );

            checkEquals(

                9,

                opcode.fanOut(),

                "opcode[2] fan-out"

            );

            checkEquals(

                1,

                opcode.driverCount(),

                "opcode[2] driver count"

            );

            inspectSignal(audit, 12);

            System.out.println();

            System.out.println(

                "High fan-out endpoint verification: PASSED"

            );

        }

        System.out.println();

        System.out.println(

            moduleName + " : ALL CHECKS PASSED"

        );

    }

    // ========================================
    // CALCULATE MEDIAN
    // ========================================

    private static double median(

        double[] measurements

    ) {

        require(

            measurements.length > 0,

            "Cannot calculate empty median"

        );

        double[] sorted =
            measurements.clone();

        Arrays.sort(sorted);

        int middle = sorted.length / 2;

        if (sorted.length % 2 == 1) {

            return sorted[middle];

        }

        return (

            sorted[middle - 1]

            + sorted[middle]

        ) / 2.0;

    }

    // ========================================
    // TEST STATISTICAL CALCULATIONS
    // ========================================

    private static void testStatistics() {

        header("STATISTICS SELF-TEST");

        double[] odd = {

            4, 6, 5, 7, 18

        };

        double[] even = {

            8, 2, 6, 4

        };

        checkEquals(

            6.0,

            median(odd),

            "Odd-sized median"

        );

        checkEquals(

            5.0,

            median(even),

            "Even-sized median"

        );

        checkEquals(

            8.0,

            Arrays.stream(odd)

                  .average()

                  .orElseThrow(),

            "Arithmetic mean"

        );

        checkEquals(

            4.0,

            Arrays.stream(odd)

                  .min()

                  .orElseThrow(),

            "Minimum"

        );

        checkEquals(

            18.0,

            Arrays.stream(odd)

                  .max()

                  .orElseThrow(),

            "Maximum"

        );

        System.out.println(

            "Minimum calculation: PASSED"

        );

        System.out.println(

            "Maximum calculation: PASSED"

        );

        System.out.println(

            "Average calculation: PASSED"

        );

        System.out.println(

            "Odd and even median: PASSED"

        );

        System.out.println(

            "STATISTICS SELF-TEST PASSED"

        );

    }

    // ========================================
    // VERIFY REPEATED IMPORT RESULT
    // ========================================

    private static void verifyRepeatedImport(

        String moduleName,

        YosysDesign design

    ) {

        Reference expected =
            REFERENCES.get(moduleName);

        checkEquals(

            moduleName,

            design.getModuleName(),

            "Repeated import module"

        );

        checkEquals(

            expected.cells(),

            design.getCellCount(),

            "Repeated import cell count"

        );

        checkEquals(

            expected.signals(),

            design.getConnectedSignalCount(),

            "Repeated import signal count"

        );

        checkEquals(

            expected.endpoints(),

            design.getTotalEndpointCount(),

            "Repeated import endpoint count"

        );

        checkEquals(

            EXPECTED_GATES.get(moduleName),

            design.getGateDistribution(),

            "Repeated import gate distribution"

        );

        require(

            design.validateDesign().isValid(),

            "Repeated import validation"

        );

    }

    // ========================================
    // PERFORMANCE BENCHMARK
    // ========================================

    private static PerformanceResult benchmark(

        YosysNetlistImporter importer,

        String moduleName

    ) throws IOException {

        header("BENCHMARK: " + moduleName);

        Path file = DIRECTORY.resolve(

            moduleName + ".json"

        );

        System.out.println(

            "Warm-up iterations: "

            + WARMUP_ITERATIONS

        );

        // Phase 1: JVM warm-up

        for (int i = 0;
                i < WARMUP_ITERATIONS;
                i++) {

            YosysDesign design =
                importer.importNetlist(

                    file,

                    moduleName

                );

            verifyRepeatedImport(

                moduleName,

                design

            );

        }

        System.out.println(

            "Warm-up completed"

        );

        // Phase 2: Timed imports

        double[] measurements =
            new double[MEASURED_ITERATIONS];

        for (int i = 0;
                i < MEASURED_ITERATIONS;
                i++) {

            long start = System.nanoTime();

            YosysDesign design =
                importer.importNetlist(

                    file,

                    moduleName

                );

            long end = System.nanoTime();

            measurements[i] =

                (end - start) / 1_000_000.0;

            // Additional verification is deliberately
            // outside the measured interval.

            verifyRepeatedImport(

                moduleName,

                design

            );

            System.out.printf(

                Locale.US,

                "Iteration %02d : %.3f ms%n",

                i + 1,

                measurements[i]

            );

        }

        // Phase 3: Calculate statistics

        double minimum =
            Arrays.stream(measurements)

                  .min()

                  .orElseThrow();

        double maximum =
            Arrays.stream(measurements)

                  .max()

                  .orElseThrow();

        double average =
            Arrays.stream(measurements)

                  .average()

                  .orElseThrow();

        double median = median(measurements);

        require(

            minimum <= median

            && median <= maximum,

            "Invalid median result"

        );

        require(

            minimum <= average

            && average <= maximum,

            "Invalid average result"

        );

        PerformanceResult result =
            new PerformanceResult(

                moduleName,

                REFERENCES.get(moduleName).cells(),

                minimum,

                maximum,

                average,

                median

            );

        System.out.println();

        System.out.println("BENCHMARK STATISTICS");

        System.out.printf(

            Locale.US,

            "Minimum time: %.3f ms%n",

            minimum

        );

        System.out.printf(

            Locale.US,

            "Maximum time: %.3f ms%n",

            maximum

        );

        System.out.printf(

            Locale.US,

            "Average time: %.3f ms%n",

            average

        );

        System.out.printf(

            Locale.US,

            "Median time: %.3f ms%n",

            median

        );

        System.out.println(

            "Repeated import consistency: PASSED"

        );

        return result;

    }

    // ========================================
    // FINAL PERFORMANCE COMPARISON
    // ========================================

    private static void displayPerformance(

        List<PerformanceResult> results

    ) {

        header("FINAL PERFORMANCE COMPARISON");

        System.out.printf(

            "%-23s %7s %12s %12s %12s %12s%n",

            "Module",

            "Cells",

            "Min(ms)",

            "Max(ms)",

            "Avg(ms)",

            "Median(ms)"

        );

        System.out.println(

            "-".repeat(85)

        );

        for (PerformanceResult result : results) {

            System.out.printf(

                Locale.US,

                "%-23s %7d %12.3f %12.3f %12.3f %12.3f%n",

                result.module(),

                result.cells(),

                result.minimum(),

                result.maximum(),

                result.average(),

                result.median()

            );

        }

        System.out.println();

        System.out.println(

            "Warm-up imports: "

            + MODULES.length * WARMUP_ITERATIONS

        );

        System.out.println(

            "Measured imports: "

            + MODULES.length * MEASURED_ITERATIONS

        );

        System.out.println(

            "Total benchmark imports: "

            + MODULES.length

            * (WARMUP_ITERATIONS

                + MEASURED_ITERATIONS)

        );

    }

    // ========================================
    // MAIN PROGRAM
    // ========================================

    public static void main(String[] args) {

        header(

            "SILICONROUTE V12 - INDEPENDENT NETLIST TEST"

        );

        System.out.println(

            "Netlist directory: " + DIRECTORY

        );

        System.out.println(

            "Java version: "

            + System.getProperty("java.version")

        );

        System.out.println(

            "Operating system: "

            + System.getProperty("os.name")

        );

        System.out.println(

            "Architecture: "

            + System.getProperty("os.arch")

        );

        YosysNetlistImporter importer =
            new YosysNetlistImporter();

        List<PerformanceResult> results =
            new ArrayList<>();

        int passedDesigns = 0;

        try {

            // Verify benchmark mathematics.

            testStatistics();

            // Independently audit all five designs.

            for (String moduleName : MODULES) {

                testDesign(

                    importer,

                    moduleName

                );

                passedDesigns++;

            }

            // Benchmark all five designs.

            for (String moduleName : MODULES) {

                results.add(

                    benchmark(

                        importer,

                        moduleName

                    )

                );

            }

            displayPerformance(results);

            header("FINAL VERIFICATION REPORT");

            System.out.println(

                "Designs verified: "

                + passedDesigns

                + "/"

                + MODULES.length

            );

            System.out.println(

                "Statistics self-test: PASSED"

            );

            System.out.println(

                "External port verification: PASSED"

            );

            System.out.println(

                "Cell and pin verification: PASSED"

            );

            System.out.println(

                "Electrical net verification: PASSED"

            );

            System.out.println(

                "Endpoint identity verification: PASSED"

            );

            System.out.println(

                "Gate distribution verification: PASSED"

            );

            System.out.println(

                "Signal alias verification: PASSED"

            );

            System.out.println(

                "High fan-out inspection: PASSED"

            );

            System.out.println(

                "Reference statistics: MATCHED"

            );

            System.out.println(

                "Performance benchmarking: PASSED"

            );

            System.out.println(

                "Repeated import consistency: PASSED"

            );

            header(

                "ALL INDEPENDENT NETLIST TESTS PASSED!"

            );

            System.out.println(

                "ALL 5 REAL HARDWARE DESIGNS VERIFIED!"

            );

            System.out.println(

                "100 MEASURED IMPORTS COMPLETED!"

            );

            System.out.println(

                "NETLIST VERIFICATION ENGINE READY"

            );

            System.out.println(

                "========================================"

            );

        } catch (IOException | RuntimeException e) {

            header("NETLIST VERIFICATION FAILED");

            System.err.println(

                "Designs passed before failure: "

                + passedDesigns

            );

            System.err.println(

                "Reason: " + e.getMessage()

            );

            e.printStackTrace();

        }

    }

}