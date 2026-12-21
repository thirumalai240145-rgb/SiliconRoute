
package com.siliconroute.analysis;

import com.siliconroute.model.ChipComponent;

public class DesignRuleChecker {

    // Check whether two components overlap
    public static boolean isOverlapping(
            ChipComponent a, ChipComponent b) {

        return a.getX() < b.getX() + b.getWidth()
            && a.getX() + a.getWidth() > b.getX()
            && a.getY() < b.getY() + b.getHeight()
            && a.getY() + a.getHeight() > b.getY();
    }

    // Check whether a component is inside the chip
    public static boolean isInsideChip(
            ChipComponent c, int chipWidth, int chipHeight) {

        return c.getWidth() > 0
            && c.getHeight() > 0
            && c.getX() >= 0
            && c.getY() >= 0
            && c.getX() + c.getWidth() <= chipWidth
            && c.getY() + c.getHeight() <= chipHeight;
    }
}
