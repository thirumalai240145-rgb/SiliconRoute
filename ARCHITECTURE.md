# SiliconRoute Architecture

## Hardware-to-analysis pipeline

1. Verilog hardware descriptions
2. Yosys logic synthesis
3. Gson JSON netlist ingestion
4. Logical and physical cell mapping
5. Dynamic floorplanning
6. Gate placement and legalization
7. External port placement
8. Physical netlist construction
9. Multilayer grid routing
10. Routing conflict analysis
11. Congestion history and priority optimization
12. Transactional rip-up and reroute
13. Negotiated congestion routing
14. Congestion-aware placement optimization
15. Pin access and escape planning
16. Routing resource optimization
17. Routing closure and independent validation
18. Static timing estimation
19. Wire delay and power estimation
20. PPA analysis
21. Unified Swing visualization studio
22. Reproducible evidence packaging

## Design principles

- Separate logical and physical representations
- Preserve previous optimization results
- Independently validate routing integrity
- Distinguish incomplete routing from valid routing
- Use repeatable benchmark scenarios
- Export machine-readable CSV evidence
- Provide interactive desktop visualizations
- Verify release files using SHA-256

## Validation scope

Abstract physical design and timing models.
No manufacturing sign-off or fabrication readiness
is claimed.
