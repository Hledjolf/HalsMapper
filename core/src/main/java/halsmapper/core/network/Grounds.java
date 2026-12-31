package halsmapper.core.network;

import halsmapper.core.world.Heightmap;
import halsmapper.core.util.LongMap;
import halsmapper.core.world.WorldView;


/** Heightmaps per chunk, read once through a {@link WorldView} and kept until a change forgets them. */
final class Grounds {
    private final WorldView view;
    // Long keys with no boxing: ground() and top() ask for a chunk once per column looked at.
    private final LongMap<Heightmap> maps = new LongMap<>(64);

    Grounds(WorldView view) {
        this.view = view;
    }

    private static long key(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    Heightmap chunk(int cx, int cz) {
        long k = key(cx, cz);
        Heightmap h = maps.get(k);
        if (h == null) {
            h = Heightmap.of(view, cx, cz);
            maps.put(k, h);
        }
        return h;
    }

    /** Ground y at a world column; {@link Heightmap#UNKNOWN} or {@link Heightmap#NONE} pass through. */
    int ground(int x, int z) {
        int s = view.sectionSize();
        return chunk(Math.floorDiv(x, s), Math.floorDiv(z, s)).groundAt(x, z);
    }

    int top(int x, int z) {
        int s = view.sectionSize();
        return chunk(Math.floorDiv(x, s), Math.floorDiv(z, s)).topAt(x, z);
    }

    /** The highest y in the analyzed volume for a column (ground + band), or minY - 1 + band without ground. */
    int volumeTop(int x, int z, int band) {
        int g = ground(x, z);
        if (g == Heightmap.UNKNOWN) return Integer.MIN_VALUE;
        if (g == Heightmap.NONE) return view.minY() - 1 + band;
        return g + band;
    }

    /** Uses a known heightmap for its chunk (a survey record's) instead of reading the world. */
    void put(Heightmap h) {
        maps.put(key(h.cx, h.cz), h);
        maxTops.remove(key(h.cx, h.cz));
    }

    void forget(int cx, int cz) {
        long k = key(cx, cz);
        maps.remove(k);
        building.remove(k);
        maxTops.remove(k);
    }

    private final LongMap<Heightmap.Builder> building = new LongMap<>();
    private final LongMap<Integer> maxTops = new LongMap<>(64);

    /**
     * For sliced jobs: works toward holding a chunk's heightmaps, reading at most one section per call. True once
     * they're held (then {@link #chunk} and the lookups cost no read); false after a read (the caller's grain).
     */
    boolean prepare(int cx, int cz) {
        long k = key(cx, cz);
        if (maps.containsKey(k)) return true;
        Heightmap.Builder b = building.get(k);
        if (b == null) {
            b = new Heightmap.Builder(view, cx, cz);
            building.put(k, b);
        }
        if (!b.step()) return false;
        maps.put(k, b.result());
        building.remove(k);
        return true;
    }

    /**
     * The highest {@link #volumeTop} over a chunk's columns ({@code Integer.MIN_VALUE} when every column is
     * unknown): no cell of the chunk above it is ever read by the analysis. Reads the heightmaps if not held. One
     * analysis uses one band, so the band isn't part of the cached value's key.
     */
    int maxVolumeTop(int cx, int cz, int band) {
        long k = key(cx, cz);
        Integer m = maxTops.get(k);
        if (m != null) return m;
        int s = view.sectionSize();
        int best = Integer.MIN_VALUE;
        for (int lz = 0; lz < s; lz++)
            for (int lx = 0; lx < s; lx++) best = Math.max(best, volumeTop(cx * s + lx, cz * s + lz, band));
        maxTops.put(k, best);
        return best;
    }
}
