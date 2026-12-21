
package com.siliconroute.model;

public class BenchmarkResult {

    // Algorithm information
    private final String algorithmName;

    // Placement information
    private final int componentCount;
    private final int expectedComponents;
    private final int violations;

    // Wire length information
    private final double estimatedWireLength;
    private final int routedLength;

    // Routing information
    private final int routedNets;
    private final int totalNets;

    // Congestion information
    private final int congestedCells;
    private final int maxCongestion;

    // Performance information
    private final double cost;
    private final double executionTime;

    // Constructor
    public BenchmarkResult(
            String algorithmName,
            int componentCount,
            int expectedComponents,
            int violations,
            double estimatedWireLength,
            int routedLength,
            int routedNets,
            int totalNets,
            int congestedCells,
            int maxCongestion,
            double cost,
            double executionTime) {

        this.algorithmName = algorithmName;

        this.componentCount = componentCount;
        this.expectedComponents = expectedComponents;
        this.violations = violations;

        this.estimatedWireLength = estimatedWireLength;
        this.routedLength = routedLength;

        this.routedNets = routedNets;
        this.totalNets = totalNets;

        this.congestedCells = congestedCells;
        this.maxCongestion = maxCongestion;

        this.cost = cost;
        this.executionTime = executionTime;
    }

    // Get algorithm name
    public String getAlgorithmName() {

        return algorithmName;
    }

    // Get component count
    public int getComponentCount() {

        return componentCount;
    }

    // Get expected component count
    public int getExpectedComponents() {

        return expectedComponents;
    }

    // Get placement violations
    public int getViolations() {

        return violations;
    }

    // Get estimated wire length
    public double getEstimatedWireLength() {

        return estimatedWireLength;
    }

    // Get actual calculated routed length
    public int getRoutedLength() {

        return routedLength;
    }

    // Get successfully routed nets
    public int getRoutedNets() {

        return routedNets;
    }

    // Get total required nets
    public int getTotalNets() {

        return totalNets;
    }

    // Get number of unrouted nets
    public int getUnroutedNets() {

        return totalNets - routedNets;
    }

    // Get congested cells
    public int getCongestedCells() {

        return congestedCells;
    }

    // Get maximum congestion
    public int getMaxCongestion() {

        return maxCongestion;
    }

    // Get optimization cost
    public double getCost() {

        return cost;
    }

    // Get execution time in seconds
    public double getExecutionTime() {

        return executionTime;
    }

    // Calculate routing completion percentage
    public double getRoutingCompletion() {

        if (totalNets == 0) {

            return 0.0;
        }

        return routedNets * 100.0 / totalNets;
    }

    // Check whether placement is valid
    public boolean isPlacementValid() {

        return expectedComponents > 0
                && componentCount == expectedComponents
                && violations == 0;
    }

    // Check whether routing is complete
    public boolean isRoutingComplete() {

        return totalNets > 0
                && routedNets == totalNets;
    }

    // Check overall design success
    public boolean isSuccessful() {

        return isPlacementValid()
                && isRoutingComplete();
    }

    // Get overall design status
    public String getStatus() {

        if (!isPlacementValid()) {

            return "FAILED";
        }

        if (!isRoutingComplete()) {

            return "INCOMPLETE";
        }

        return "PASSED";
    }

    // Convert benchmark result into readable text
    @Override
    public String toString() {

        return String.format(
                "%s | Components: %d/%d"
                + " | Routed Nets: %d/%d"
                + " | Routed Length: %d um"
                + " | Congested Cells: %d"
                + " | Violations: %d"
                + " | Cost: %.2f"
                + " | Time: %.3f s"
                + " | Status: %s",

                algorithmName,
                componentCount,
                expectedComponents,
                routedNets,
                totalNets,
                routedLength,
                congestedCells,
                violations,
                cost,
                executionTime,
                getStatus());
    }
}
