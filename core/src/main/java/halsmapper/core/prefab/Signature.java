package halsmapper.core.prefab;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Box;

/**
 * One prefab in one orientation (and palette), ready to match (V1.0 §3.6). Cells are relative to the first
 * anchor, which sits at (0, 0, 0) and is always cell 0. Cells 1 and 2 are the other two anchors. Wildcard
 * cells are kept for the bounds but never counted.
 */
public final class Signature {
    public final String prefab;
    public final String family;
    /** Yaw in degrees: 0, 90, 180, 270 (clockwise seen from above, north = -z). */
    public final int rotation;
    public final boolean mirrored;
    public final int palette;
    final int[] dx;
    final int[] dy;
    final int[] dz;
    final String[] key;
    final boolean[] wild;
    /** Non-wildcard cells: what the match percentage is out of. */
    public final int counted;
    /** Bounds relative to the first anchor. */
    public final Box relBounds;

    private BlockTable idsFor;
    private int[] ids;

    /** With the counted cells and the bounds already worked out (the sliced builder does so as it goes). */
    Signature(String prefab, String family, int rotation, boolean mirrored, int palette,
              int[] dx, int[] dy, int[] dz, String[] key, boolean[] wild, int counted, Box relBounds) {
        this.prefab = prefab;
        this.family = family;
        this.rotation = rotation;
        this.mirrored = mirrored;
        this.palette = palette;
        this.dx = dx;
        this.dy = dy;
        this.dz = dz;
        this.key = key;
        this.wild = wild;
        this.counted = counted;
        this.relBounds = relBounds;
    }

    Signature(String prefab, String family, int rotation, boolean mirrored, int palette,
              int[] dx, int[] dy, int[] dz, String[] key, boolean[] wild) {
        this.prefab = prefab;
        this.family = family;
        this.rotation = rotation;
        this.mirrored = mirrored;
        this.palette = palette;
        this.dx = dx;
        this.dy = dy;
        this.dz = dz;
        this.key = key;
        this.wild = wild;
        int c = 0;
        Box b = new Box();
        for (int i = 0; i < dx.length; i++) {
            if (!wild[i]) c++;
            b.add(dx[i], dy[i], dz[i]);
        }
        this.counted = c;
        this.relBounds = b;
    }

    public int size() { return dx.length; }
    public int dx(int i) { return dx[i]; }
    public int dy(int i) { return dy[i]; }
    public int dz(int i) { return dz[i]; }
    public String key(int i) { return key[i]; }
    public boolean wildcard(int i) { return wild[i]; }

    /** The first anchor's block key: matching starts where it occurs. */
    public String anchorKey() {
        return key[0];
    }

    /** Runtime block ids for each cell under one block table; -2 for a key the table doesn't know (never matches). */
    int[] ids(BlockTable blocks) {
        if (idsFor != blocks || ids == null) {
            int[] out = new int[key.length];
            for (int i = 0; i < key.length; i++) {
                BlockInfo b = blocks.byKey(key[i]);
                out[i] = b == null ? -2 : b.id;
            }
            ids = out;
            idsFor = blocks;
        }
        return ids;
    }

    /** World bounds when the first anchor is at (ax, ay, az). */
    public Box boundsAt(int ax, int ay, int az) {
        return new Box(ax + relBounds.minX, ay + relBounds.minY, az + relBounds.minZ,
            ax + relBounds.maxX, ay + relBounds.maxY, az + relBounds.maxZ);
    }

    @Override
    public String toString() {
        return prefab + " r" + rotation + (mirrored ? "m" : "") + " p" + palette + " (" + counted + ")";
    }
}
