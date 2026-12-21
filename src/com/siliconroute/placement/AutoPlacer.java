
package com.siliconroute.placement;

import java.util.ArrayList;
import com.siliconroute.model.ChipComponent;
import com.siliconroute.analysis.DesignRuleChecker;

public class AutoPlacer {

    public static ChipComponent placeComponent(
            String name,
            int width,
            int height,
            int chipWidth,
            int chipHeight,
            ArrayList<ChipComponent> placedComponents) {

        if (width <= 0 || height <= 0) {
            return null;
        }

        for (int y = 0; y <= chipHeight - height; y++) {

            for (int x = 0; x <= chipWidth - width; x++) {

                ChipComponent candidate =
                        new ChipComponent(name, width, height, x, y);

                boolean overlap = false;

                for (ChipComponent existing : placedComponents) {

                    if (DesignRuleChecker.isOverlapping(
                            candidate, existing)) {

                        overlap = true;
                        break;
                    }
                }

                if (!overlap) {
                    return candidate;
                }
            }
        }

        return null;
    }
}
