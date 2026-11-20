package halsmapper.core.inventory;

import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.world.Heightmap;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * A chunk column (V1.0 §2.2): its section summaries, the two surface heightmaps derived from them, and the
 * entity-side facts (spawners, prefab hits).
 *
 * <p>The heightmaps aren't stored separately: each section keeps its own column tops, and a column's height
 * is read from the top section down. So a column is {@link Heightmap#UNKNOWN} while any section above its top
 * cell is missing or dirty, which is exactly the invalidation rule of §2.2.
 */
public final class ChunkRecord {
    public final int cx;
    public final int cz;
    public final int size;
    public final int minSection;
    public final int maxSection;
    public final TreeMap<Integer, SectionSummary> sections = new TreeMap<>();
    public final List<SpawnerRecord> spawners = new ArrayList<>();
    public final List<PrefabHit> prefabHits = new ArrayList<>();

    public ChunkRecord(int cx, int cz, int size, int minSection, int maxSection) {
        this.cx = cx;
        this.cz = cz;
        this.size = size;
        this.minSection = minSection;
        this.maxSection = maxSection;
    }

    public SectionSummary section(int sy) {
        return sections.get(sy);
    }

    /** {@code top} for a local column: a y, {@link Heightmap#NONE} or {@link Heightmap#UNKNOWN}. */
    public int top(int lx, int lz) {
        return height(lx, lz, true);
    }

    /** {@code ground} for a local column: a y, {@link Heightmap#NONE} or {@link Heightmap#UNKNOWN}. */
    public int ground(int lx, int lz) {
        return height(lx, lz, false);
    }

    private int height(int lx, int lz, boolean top) {
        int i = lz * size + lx;
        for (int sy = maxSection; sy >= minSection; sy--) {
            SectionSummary s = sections.get(sy);
            if (s == null || s.dirty) return Heightmap.UNKNOWN;
            short[] col = top ? s.columnTop : s.columnGround;
            if (col == null) return Heightmap.UNKNOWN;
            if (col[i] >= 0) return sy * size + col[i];
        }
        return Heightmap.NONE;
    }

    /** True when every column's {@code top} is known (a y or none). */
    public boolean topsKnown() {
        for (int lz = 0; lz < size; lz++)
            for (int lx = 0; lx < size; lx++)
                if (top(lx, lz) == Heightmap.UNKNOWN) return false;
        return true;
    }

    /** The highest {@code top} over all columns, NONE when no column has one, UNKNOWN if any is unknown. */
    public int maxTop() {
        int best = Heightmap.NONE;
        for (int lz = 0; lz < size; lz++) {
            for (int lx = 0; lx < size; lx++) {
                int t = top(lx, lz);
                if (t == Heightmap.UNKNOWN) return Heightmap.UNKNOWN;
                if (t != Heightmap.NONE && (best == Heightmap.NONE || t > best)) best = t;
            }
        }
        return best;
    }

    /** Both heightmaps as a {@link Heightmap}, unknown columns marked {@link Heightmap#UNKNOWN}. */
    public Heightmap heightmap() {
        Heightmap h = new Heightmap(cx, cz, size);
        for (int lz = 0; lz < size; lz++) {
            for (int lx = 0; lx < size; lx++) {
                h.setTop(lx, lz, top(lx, lz));
                h.setGround(lx, lz, ground(lx, lz));
            }
        }
        return h;
    }

    /** Rough memory use, for the cache cap. */
    public long estimatedBytes() {
        long b = 128 + spawners.size() * 64L + prefabHits.size() * 128L;
        for (SectionSummary s : sections.values()) {
            b += 160 + (s.blocks.size() + s.exposed.size() + s.fluids.size() + s.env.size()) * 48L
                + s.ores.size() * 48L + s.fluidSurface.size() * 48L;
            if (s.columnTop != null) b += s.columnTop.length * 2L;
            if (s.columnGround != null) b += s.columnGround.length * 2L;
        }
        return b;
    }
}
