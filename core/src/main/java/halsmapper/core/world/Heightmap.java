package halsmapper.core.world;

import halsmapper.core.blocks.BlockInfo;

import java.util.Arrays;

/**
 * Two heights per chunk column (design V1.0 §2.2, HM-D007):
 * <ul>
 *   <li>{@code top}: the y of the highest movement-blocking cell;</li>
 *   <li>{@code ground}: the y of the highest terrain cell, ignoring leaves, logs, plants, crops, built blocks
 *       and furnishings, so forest canopy and roofs aren't caves.</li>
 * </ul>
 * Each is {@link #NONE} when the column has no such cell, or {@link #UNKNOWN} when the chunk couldn't be read.
 * A cell is under the sky when it's above its column's {@code top}.
 */
public final class Heightmap {
    public static final int NONE = Integer.MIN_VALUE;
    public static final int UNKNOWN = Integer.MIN_VALUE + 1;

    public final int cx;
    public final int cz;
    public final int size;
    private final int[] top;
    private final int[] ground;

    public Heightmap(int cx, int cz, int size) {
        this.cx = cx;
        this.cz = cz;
        this.size = size;
        this.top = new int[size * size];
        this.ground = new int[size * size];
        Arrays.fill(top, NONE);
        Arrays.fill(ground, NONE);
    }

    /** Terrain for {@code ground}: blocks movement and is natural ground, not trees, plants, crops, buildings or furnishings. */
    public static boolean isTerrain(BlockInfo b) {
        if (!b.blocksMovement) return false;
        switch (b.cls) {
            case STONE:
            case SOIL:
            case SAND:
            case ORE:
            case SNOW:
            case OTHER:
                return true;
            default:
                return false;
        }
    }

    /** Local column (0..size-1). */
    public int top(int lx, int lz) {
        return top[lz * size + lx];
    }

    public int ground(int lx, int lz) {
        return ground[lz * size + lx];
    }

    public void setTop(int lx, int lz, int y) {
        top[lz * size + lx] = y;
    }

    public void setGround(int lx, int lz, int y) {
        ground[lz * size + lx] = y;
    }

    /** True when the chunk couldn't be read. */
    public boolean isUnknown() {
        return top[0] == UNKNOWN;
    }

    /** {@code top} at a world column in this chunk. */
    public int topAt(int x, int z) {
        return top(Math.floorMod(x, size), Math.floorMod(z, size));
    }

    /** {@code ground} at a world column in this chunk. */
    public int groundAt(int x, int z) {
        return ground(Math.floorMod(x, size), Math.floorMod(z, size));
    }

    /** True when the world cell (x, y, z) in this chunk has no movement-blocking cell above it. False if unknown. */
    public boolean underSky(int x, int y, int z) {
        int t = topAt(x, z);
        if (t == UNKNOWN) return false;
        return t == NONE || y > t;
    }

    /** Height of y above this column's ground (negative below it); y itself when the column has no ground. */
    public int aboveGround(int x, int y, int z) {
        int g = groundAt(x, z);
        if (g == NONE || g == UNKNOWN) return y;
        return y - g;
    }

    private static Heightmap unknown(int cx, int cz, int size) {
        Heightmap h = new Heightmap(cx, cz, size);
        Arrays.fill(h.top, UNKNOWN);
        Arrays.fill(h.ground, UNKNOWN);
        return h;
    }

    /** Computes a chunk's heightmaps from the top section down. All UNKNOWN when the chunk isn't loaded. */
    public static Heightmap of(WorldView view, int cx, int cz) {
        Builder b = new Builder(view, cx, cz);
        while (!b.step()) {
            // one section per call
        }
        return b.result();
    }

    /**
     * {@link #of} a section at a time, for a sliced job: each {@link #step} reads and folds in at most one section
     * (a world read), so no grain holds the world's thread for a whole column. The same heightmaps as {@link #of}.
     */
    public static final class Builder {
        private final WorldView view;
        private final int cx, cz, size;
        private Heightmap h;
        private int sy;
        private int remaining;
        private boolean done;

        public Builder(WorldView view, int cx, int cz) {
            this.view = view;
            this.cx = cx;
            this.cz = cz;
            this.size = view.sectionSize();
            if (!view.source().isLoaded(cx, cz)) {
                h = unknown(cx, cz, size);
                done = true;
                return;
            }
            h = new Heightmap(cx, cz, size);
            remaining = size * size;
            sy = view.source().maxSection();
        }

        /** Reads at most one section; true once the heightmaps are complete. */
        public boolean step() {
            if (done) return true;
            if (sy < view.source().minSection() || remaining <= 0) {
                done = true;
                return true;
            }
            SectionData s = view.section(cx, sy, cz);
            if (s == null) {
                h = unknown(cx, cz, size);
                done = true;
                return true;
            }
            remaining = h.addSection(s, view.blocks());
            sy--;
            return false;
        }

        /** The heightmaps, once {@link #step} has answered true. */
        public Heightmap result() {
            return done ? h : null;
        }
    }

    /**
     * Folds one section into the heightmaps; sections must come top down. Returns how many columns still lack a
     * ground (the caller can stop at 0). Usable by the scanner, which already holds each section's copy.
     */
    public int addSection(SectionData s, halsmapper.core.blocks.BlockTable blocks) {
        int remaining = 0;
        for (int lz = 0; lz < size; lz++) {
            for (int lx = 0; lx < size; lx++) {
                boolean needTop = top(lx, lz) == NONE;
                boolean needGround = ground(lx, lz) == NONE;
                if (!needTop && !needGround) continue;
                for (int ly = size - 1; ly >= 0 && (needTop || needGround); ly--) {
                    BlockInfo b = blocks.get(s.blocks[s.index(lx, ly, lz)]);
                    if (needTop && b.blocksMovement) {
                        setTop(lx, lz, s.originY() + ly);
                        needTop = false;
                    }
                    if (needGround && isTerrain(b)) {
                        setGround(lx, lz, s.originY() + ly);
                        needGround = false;
                    }
                }
                if (needGround) remaining++;
            }
        }
        return remaining;
    }
}
