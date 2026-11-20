package halsmapper.core.directions;

import halsmapper.core.geom.Pos;

/**
 * One overland step (design V1.2 §1.7): the one feature followed or made for, and what ends the leg. Data only;
 * {@link PathDescriber} turns it into words in a style.
 */
public final class OverlandLeg {
    /** What to follow or make for. */
    public enum Feature { RIVER, CROSS, LAKE, RIDGE, VALLEY, CLIFF, LANDMARK, BEARING }

    /** What ends the leg, when it isn't simply the leg's distance. */
    public enum Until { NONE, FOREST_OUT, FOREST_IN, ZONE, CLIFF }

    public final Pos from;
    public final Pos to;
    public final int length;
    public Feature feature = Feature.BEARING;
    /** RIVER: "downstream", "upstream" or "along". */
    public String flow;
    /** LANDMARK: its name in words. */
    public String landmark;
    public Pos landmarkPos;
    /** BEARING: heading from {@link #from} to {@link #to}. LAKE: the side of the lake the leg passes (heading from the lake). */
    public int heading;
    /** LAKE: the water is sea (by zone or biome), not a lake. */
    public boolean sea;
    public Until until = Until.NONE;
    /** ZONE: the zone keys before and after. */
    public String zoneFrom;
    public String zoneTo;

    public OverlandLeg(Pos from, Pos to, int length) {
        this.from = from;
        this.to = to;
        this.length = length;
    }

    @Override
    public String toString() {
        return feature + (flow != null ? " " + flow : "") + (landmark != null ? " " + landmark : "") + " until " + until + " (" + length + ")";
    }
}
