# SiliconRoute V19 - Project Results

| Design | Gates | Nets | Pins | Modeled delay (ps) | Modeled power (uW) |
|---|---:|---:|---:|---:|---:|
| simple_and | 1 | 3 | 6 | 24.12 | 1.64 |
| half_adder | 2 | 4 | 10 | 37.50 | 4.43 |
| full_adder | 5 | 8 | 20 | 77.12 | 9.43 |
| ripple_carry_adder | 20 | 29 | 74 | 205.48 | 38.46 |
| alu_4bit | 119 | 130 | 375 | 385.32 | 337.27 |

## Combined statistics

- Physical gates: 147
- Electrical nets: 174
- Physical pins: 485
- Sink endpoints: 311
- Physical cell area: 1290 abstract units

## ALU routing reference

- Connected sinks: 195 / 245
- Actual routing connectivity: 79.5918%

## Historical measured ALU progression

| Version | Connected sink percentage |
|---|---:|
| V13 two-layer routing | 32.6531% |
| V13 four-layer routing | 40.0000% |
| V14 negotiated routing | 46.1224% |
| V15 joint optimization | 55.9184% |
| V16 resource optimization | 74.2857% |
| V17 routing closure | 79.5918% |

Routing connectivity is not manufacturing yield.

The best recorded V17 ALU result retains
50 disconnected sinks and 34 open nets.
Route integrity passed within the abstract model.

V18 timing and power values are modeled estimates,
not technology-characterized sign-off measurements.
