package halsmapper.core.inventory;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * What one section holds (design V1.0 §2.1). Histograms are keyed by stable block, fluid and environment keys
 * and kept sorted, so output and files are deterministic.
 */
public final class SectionSummary {
    /** Cap on ore positions kept per section; the rest only counted ({@link #oreOverflow}). */
    public static final int MAX_ORES = 256;
    /** Cap on fluid surface positions kept per section ({@link #fluidSurfaceOverflow}). */
    public static final int MAX_FLUID_SURFACE = 64;

    /** Faces, for {@link #pendingFaces}: bit (1 << face). */
    public static final int WEST = 0, EAST = 1, DOWN = 2, UP = 3, NORTH = 4, SOUTH = 5;

    public final int cx;
    public final int sy;
    public final int cz;
    public final int size;

    /**
     * 64-bit hash of the runtime block and fluid ids, as two halves. Runtime ids are stable within one server
     * build, which is all revalidation needs: a build change invalidates every summary anyway (§2.4).
     */
    public int hashHi;
    public int hashLo;
    public final TreeMap<String, Integer> blocks = new TreeMap<>();
    /** Non-air blocks with a face touching an open cell (air, passable) or fluid. */
    public final TreeMap<String, Integer> exposed = new TreeMap<>();
    public final List<OreSpot> ores = new ArrayList<>();
    public int oreOverflow;
    public final TreeMap<String, Integer> fluids = new TreeMap<>();
    /** Fluid cells with an open, fluid-free cell above. */
    public final List<FluidSpot> fluidSurface = new ArrayList<>();
    public int fluidSurfaceOverflow;
    public final TreeMap<String, Integer> env = new TreeMap<>();
    /** Open cells: air and passable blocks. */
    public int air;
    /** Cells of class {@code built}. */
    public int built;
    /** Game tick and server build that produced it. */
    public long tick;
    public String build;
    /**
     * Faces whose neighbour wasn't available when summarized: exposure along them is unfinished (cells there
     * aren't counted as exposed yet). 0 when exposure is complete.
     */
    public int pendingFaces;
    /**
     * The cells along those faces, kept in memory so a face is finished when its neighbour loads without re-reading
     * this section (V1.0 §1.4). Null when exposure is complete, or after the summary was loaded from disk (then
     * the section is read once more to finish it). Counts from an unfinished face are lower bounds ("at least").
     */
    public PendingCells pending;
    /**
     * Per local column (index {@code lz * size + lx}): local y of the highest movement-blocking cell, or -1.
     * Feeds the chunk's {@code top} heightmap.
     */
    public short[] columnTop;
    /** Same for the highest terrain cell (the chunk's {@code ground} heightmap). */
    public short[] columnGround;

    // Memory only: never written to files.
    /** When the content was last confirmed (read and hashed), from the Clock port. */
    public long checkedMillis;
    /** Marked by a change event; rescanned the next time someone asks. */
    public boolean dirty;

    public SectionSummary(int cx, int sy, int cz, int size) {
        this.cx = cx;
        this.sy = sy;
        this.cz = cz;
        this.size = size;
    }

    public long key() {
        return sectionKey(cx, sy, cz);
    }

    public static long sectionKey(int cx, int sy, int cz) {
        return (((long) cx & 0x1fffff) << 42) | (((long) sy & 0x1fffff) << 21) | ((long) cz & 0x1fffff);
    }

    public int volume() {
        return size * size * size;
    }

    public boolean exposureComplete() {
        return pendingFaces == 0;
    }

    /** All open cells, no fluid: nothing to find here. */
    public boolean isEmpty() {
        return air == volume() && fluids.isEmpty();
    }

    /** Adds 1 to a histogram entry. */
    public static void bump(TreeMap<String, Integer> m, String k) {
        bump(m, k, 1);
    }

    /** Adds n to a histogram entry. */
    public static void bump(TreeMap<String, Integer> m, String k, int n) {
        Integer have = m.get(k);
        m.put(k, have == null ? n : have + n);
    }

    /** An ore cell. Position in world coordinates. */
    public static final class OreSpot {
        public final Pos pos;
        public final String key;
        public boolean exposed;

        public OreSpot(Pos pos, String key, boolean exposed) {
            this.pos = pos;
            this.key = key;
            this.exposed = exposed;
        }
    }

    /** A fluid surface cell. Position in world coordinates. */
    public static final class FluidSpot {
        public final Pos pos;
        public final String key;

        public FluidSpot(Pos pos, String key) {
            this.pos = pos;
            this.key = key;
        }
    }
}
