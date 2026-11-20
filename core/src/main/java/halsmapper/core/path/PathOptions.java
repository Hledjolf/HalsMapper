package halsmapper.core.path;

/** Costs and limits for {@link PathFinder} (design V1.1 §3). */
public final class PathOptions {
    /** Cost per block climbed up. */
    public double climbCost = 4;
    /** Cost per block dropped down. */
    public double dropCost = 2;
    /**
     * Falls inside an edge (Edge#dropBy) bigger than this are refused going down; any fall is refused going up (it
     * can't be climbed). Integer.MAX_VALUE = no limit going down (playtest 2026-11-16).
     */
    public int maxFall = Integer.MAX_VALUE;
    /** Added cost per block of swimming (swim edges, and wet edges), on top of the length. */
    public double swimCost = 6;
    /** Take hazard edges (lava). Off by default: they cost infinity. */
    public boolean allowHazard;
    /** Use provisional edges (next to unexplored ground). On by default; the route is then flagged. */
    public boolean allowProvisional = true;
    /** Give up after expanding this many nodes. */
    public int maxExpansions = 200000;

    public static PathOptions defaults() {
        return new PathOptions();
    }
}
