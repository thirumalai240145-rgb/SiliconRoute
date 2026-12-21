# SiliconRoute V19

### Intelligent Java-Based VLSI Physical Design and EDA Studio

SiliconRoute is an academic electronic design automation platform
that integrates real hardware netlists with physical design,
multilayer routing, optimization, timing and power estimation,
and interactive desktop visualization.

## Project Highlights

| Metric | Result |
|---|---:|
| Java source files | 84 |
| Real hardware designs | 5 |
| Physical logic gates | 147 |
| Electrical nets | 174 |
| Physical pins | 485 |
| Sink endpoints | 311 |
| Final release tests passed | 28/28 |
| ALU routing connectivity | 79.5918% |
| Additional connected ALU sinks | 115 |

## Key Features

- Real Verilog and Yosys JSON netlist integration
- Dynamic floorplanning
- Automatic gate placement and legalization
- Simulated annealing placement
- Multilayer grid-based signal routing
- A-star pathfinding
- Congestion analysis and visualization
- Rip-up and reroute optimization
- Negotiated congestion routing
- Congestion-aware placement optimization
- Pin access and escape planning
- Routing resource optimization
- Independent routing integrity validation
- Static timing estimation
- Wire delay and power modeling
- Power, performance and area analysis
- Interactive Java Swing dashboard
- CSV and high-resolution PNG report exports
- SHA-256 release integrity verification
- macOS desktop application packaging

## System Architecture

```mermaid
flowchart TD
    A[Verilog Hardware Design] --> B[Yosys Synthesis]
    B --> C[JSON Netlist Import]
    C --> D[Physical Cell Mapping]
    D --> E[Floorplanning]
    E --> F[Placement and Legalization]
    F --> G[Multilayer Routing]
    G --> H[Congestion Optimization]
    H --> I[Routing Integrity Validation]
    I --> J[Timing and Power Estimation]
    J --> K[Unified EDA Studio]
    K --> L[Benchmark Reports and Visualization]
```

## Hardware Benchmark Results

| Design | Gates | Nets | Pins | Modeled Delay ps | Modeled Power uW |
|---|---:|---:|---:|---:|---:|
| Simple AND | 1 | 3 | 6 | 24.12 | 1.64 |
| Half Adder | 2 | 4 | 10 | 37.50 | 4.43 |
| Full Adder | 5 | 8 | 20 | 77.12 | 9.43 |
| Ripple Carry Adder | 20 | 29 | 74 | 205.48 | 38.46 |
| 4-bit ALU | 119 | 130 | 375 | 385.32 | 337.27 |

## ALU Routing Optimization

| Development stage | Sink connectivity |
|---|---:|
| V13 Original Router | 32.6531% |
| V13 Four-Layer Router | 40.0000% |
| V14 Negotiated Routing | 46.1224% |
| V15 Joint Placement Optimization | 55.9184% |
| V16 Access-Aware Routing | 60.0000% |
| V16 Resource Optimization | 74.2857% |
| V17 Final Routing Closure | 79.5918% |
| V19 Unified EDA Studio | 79.5918% |

The connected sink count increased from 80 to 195 out of 245,
representing an improvement of 46.9388 percentage points,
or 143.75% relative to the original connectivity.

These results compare successive routing configurations
and optimization algorithms.

## Technology Stack

- Java 21 source compatibility
- Java Swing
- Eclipse IDE
- Gson
- Verilog
- Yosys
- Graph search algorithms
- Optimization algorithms
- macOS jpackage

## Repository Structure

```text
SiliconRoute/
├── src/
│   └── com/siliconroute/
├── SiliconRoute_EDA/
│   ├── simple_and.v
│   ├── simple_and.json
│   ├── half_adder.v
│   ├── half_adder.json
│   ├── full_adder.v
│   ├── full_adder.json
│   ├── ripple_carry_adder.v
│   ├── ripple_carry_adder.json
│   ├── alu_4bit.v
│   └── alu_4bit.json
├── ARCHITECTURE.md
├── PROJECT_RESULTS.md
└── README.md
```

## Build and Run

### Requirements

- JDK 21 or a compatible newer JDK
- Eclipse IDE for Java Developers
- Compatible Gson library
- Yosys for rebuilding the hardware netlists

### Eclipse Entry Point

Import the Java source into an Eclipse Java project,
configure Gson in the build path, and run:

`com.siliconroute.studio.SiliconRouteStudio`

The existing engines expect hardware data and historical
reports under `Documents/SiliconRoute_EDA` in the user's
home directory.

The full dashboard requires the original benchmark reports
and visualization assets in addition to the netlists.
A clean-machine installation using only this repository
has not yet been verified.

## Validation and Limitations

- Five real synthesized hardware designs evaluated.
- All 28 final release tests passed locally.
- ALU routing integrity validation passed.
- ALU routing remains incomplete: 50 disconnected sinks
  and 34 open electrical nets.
- Timing and power results are modeled estimates.
- The technology model uses abstract layout units.
- Technology-specific DRC and manufacturing sign-off
  have not been performed.

## Documentation

- [System Architecture](ARCHITECTURE.md)
- [Detailed Project Results](PROJECT_RESULTS.md)

## Project Purpose

Developed as an academic VLSI engineering project
to explore ASIC physical design automation,
hardware analysis and optimization algorithms
through Java software development.

**SiliconRoute V19 — Academic EDA Research Prototype**


## Dashboard Gallery

### SiliconRoute V19 - Unified EDA Studio

![Unified EDA Studio](SiliconRoute_EDA/studio_visuals/siliconroute_v19_studio_overview.png)

### V18 - Timing and Power Analysis

![Timing and Power](SiliconRoute_EDA/timing_power_visuals/alu_timing_power_dashboard.png)

### V17 - Routing Closure

![Routing Closure](SiliconRoute_EDA/closure_visuals/alu_routing_closure_dashboard.png)

### V15 - Placement Optimization

![Placement Optimization](SiliconRoute_EDA/placement_optimization_visuals/alu_placement_optimization_dashboard.png)

### V14 - Routing Optimization

![Routing Optimization](SiliconRoute_EDA/optimization_visuals/alu_optimization_dashboard.png)

## V19.1 — Dashboard Integration Update

- Unified navigation for V13 to V19 development stages.
- V13 historical routing benchmark dashboard.
- V14 congestion dashboard shortcut.
- V16 resource optimization dashboard.
- High-resolution historical PNG exports (2400 x 1800).
- Existing routing and modeled PPA results preserved.

### V13 — Initial Routing

![V13 Dashboard](SiliconRoute_EDA/studio_visuals/siliconroute_v13_historical_dashboard.png)

### V16 — Resource Optimization

![V16 Dashboard](SiliconRoute_EDA/studio_visuals/siliconroute_v16_historical_dashboard.png)

V13 and V16 display recorded historical benchmark results.
They do not execute new routing or reconstruct physical layouts.
