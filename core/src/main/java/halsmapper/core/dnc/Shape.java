package halsmapper.core.dnc;

import java.util.Locale;

/** A change cluster's shape (V1.0 §6.3). FLUID is ours, for fluid clusters when fluids are compared. */
public enum Shape {
    TUNNEL, PIT, ROOM, CLEARING, EXCAVATION, WALL, FLOOR, ROOF, STRUCTURE, PILLAR, SCATTER, FLUID;

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
