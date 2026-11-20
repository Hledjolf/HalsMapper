package halsmapper.core.world;

import java.util.Arrays;

/**
 * One section's cells, copied out of the game into plain arrays ("copy, then compute", V1.0 §1.4). All the
 * heavy work (summaries, diffs, distance fields) runs on these, never on game objects.
 *
 * <p>Cells are indexed {@code (y * size + z) * size + x} in local coordinates 0..size-1. The section's
 * world origin is {@code (cx * size, sy * size, cz * size)}.
 */
public final class SectionData {
    public final int size;
    public int cx;
    public int sy;
    public int cz;
    /** Runtime block ids (see {@link halsmapper.core.blocks.BlockTable}). */
    public final int[] blocks;
    /** Runtime fluid ids, 0 = none (see {@link halsmapper.core.blocks.NameTable}). */
    public final int[] fluids;
    /** Fluid level per cell, 0 when no fluid. */
    public final byte[] fluidLevel;
    /** Runtime environment ids, 0 = none. */
    public final int[] env;

    public SectionData(int size) {
        this.size = size;
        int n = size * size * size;
        blocks = new int[n];
        fluids = new int[n];
        fluidLevel = new byte[n];
        env = new int[n];
    }

    public int volume() {
        return blocks.length;
    }

    public int index(int lx, int ly, int lz) {
        return (ly * size + lz) * size + lx;
    }

    public int originX() { return cx * size; }
    public int originY() { return sy * size; }
    public int originZ() { return cz * size; }

    public int block(int lx, int ly, int lz) {
        return blocks[index(lx, ly, lz)];
    }

    /** Sets where this copy sits and clears it to air (id 0) with no fluid. */
    public void reset(int cx, int sy, int cz) {
        this.cx = cx;
        this.sy = sy;
        this.cz = cz;
        Arrays.fill(blocks, 0);
        Arrays.fill(fluids, 0);
        Arrays.fill(fluidLevel, (byte) 0);
        Arrays.fill(env, 0);
    }

    public void copyFrom(SectionData o) {
        if (o.size != size) throw new IllegalArgumentException("size " + o.size + " != " + size);
        cx = o.cx;
        sy = o.sy;
        cz = o.cz;
        System.arraycopy(o.blocks, 0, blocks, 0, blocks.length);
        System.arraycopy(o.fluids, 0, fluids, 0, fluids.length);
        System.arraycopy(o.fluidLevel, 0, fluidLevel, 0, fluidLevel.length);
        System.arraycopy(o.env, 0, env, 0, env.length);
    }

    public SectionData copy() {
        SectionData c = new SectionData(size);
        c.copyFrom(this);
        return c;
    }
}
