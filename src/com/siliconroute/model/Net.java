
package com.siliconroute.model;

public class Net {

    private String name;

    private ChipComponent source;
    private ChipComponent destination;

    public Net(String name, ChipComponent source,
               ChipComponent destination) {

        this.name = name;
        this.source = source;
        this.destination = destination;
    }

    public String getName() {
        return name;
    }

    public ChipComponent getSource() {
        return source;
    }

    public ChipComponent getDestination() {
        return destination;
    }

    // Calculate estimated wire length
    public double calculateWireLength() {

        double x1 = source.getX()
                + source.getWidth() / 2.0;

        double y1 = source.getY()
                + source.getHeight() / 2.0;

        double x2 = destination.getX()
                + destination.getWidth() / 2.0;

        double y2 = destination.getY()
                + destination.getHeight() / 2.0;

        return Math.abs(x2 - x1)
                + Math.abs(y2 - y1);
    }
}
