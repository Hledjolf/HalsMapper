package halsmapper.core.rooms;

/** Thresholds for the room analyzer (design V1.1 §2.6). Operator-tunable through {@code network.json}. */
public final class RoomOptions {
    /** A cell is constructed when built blocks are at least this percent of the filled cells around it. */
    public int constructedPercent = 20;
    /** ...and there are at least this many built blocks around it (one stray plank isn't a house). */
    public int minBuilt = 3;
    /** Half-size of the window for that test: 2 gives the design's 5x5x5. */
    public int window = 2;
    /** Dilation of constructed cells into zones, closing gaps at doorways. */
    public int dilation = 2;
    /** An open cell is roofed when a structural block is above it within this many cells. */
    public int maxCeiling = 12;
    /** A room needs at least this many floored cells. */
    public int minFloored = 8;
    /** Portals: gaps up to this wide between walls. */
    public int maxGap = 3;
    /** Portals: through walls (or floors) up to this thick. */
    public int maxWallThickness = 3;
    /** Corridors: principal-axis elongation at least this, and width at most {@link #corridorWidth}. */
    public int corridorElongation = 4;
    public int corridorWidth = 3;

    public RoomOptions() {}
}
