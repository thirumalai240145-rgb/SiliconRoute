
package com.siliconroute.model;

public class ChipComponent {

    private String name;
    private int width;
    private int height;

    // New coordinate variables
    private int x;
    private int y;

    // Constructor
    public ChipComponent(String name, int width,
                         int height, int x, int y) {

        this.name = name;
        this.width = width;
        this.height = height;
        this.x = x;
        this.y = y;
    }

    // Getter methods
    public String getName() {
        return name;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getX() {
        return x;
    }

    public int getY() {
        return y;
    }

    public int calculateArea() {
        return width * height;
    }

    public void displayDetails() {
        System.out.println("Component: " + name);
        System.out.println("Position: (" + x + ", " + y + ")");
        System.out.println("Width: " + width + " um");
        System.out.println("Height: " + height + " um");
        System.out.println("Area: " + calculateArea() + " um^2");
        System.out.println("--------------------");
    }
}
