package halsmapper.core.world;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.util.LongMap;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Cell-by-cell access across section borders, for flood fills, detectors and analyzers. Each section is
 * copied once on first touch and kept until {@link #clear()}, so a job sees one consistent copy per section.
 * {@link #sectionsRead()} counts copies, which is what a job charges against its slice.
 */
public final class WorldView {
    /** Block id answered for cells outside the world or in chunks that aren't loaded. */
    public static final int UNKNOWN = -1;

    private final ChunkSource source;
    private final int size;
    // Keyed by packed coordinates with no boxing: the survey touches sections millions of times a minute.
    private final LongMap<SectionData> cache = new LongMap<>(256);
    // The last section answered, since a fill or a scan touches the same one many times running.
    private long lastKey;
    private SectionData last;
    private final SectionData missing;
    private int sectionsRead;
    /** When on, a section not in the cache isn't read: it's recorded in {@link #misses} and answered as unknown. */
    private boolean cachedOnly;
    private final List<int[]> misses = new ArrayList<>();
    private final Set<Long> missed = new HashSet<>();

    /**
     * Cache-only mode, for a computation off the world thread (V1.1 §2.9.3): sections already read are answered,
     * others are recorded as misses and answered unknown, never read. A job computes like this, takes the misses,
     * reads them on the world thread, and redoes whatever saw a miss, so the result is the same as reading on demand.
     */
    public void cachedOnly(boolean on) {
        cachedOnly = on;
    }

    /** Sections wanted while cache-only, {cx, sy, cz} in the order first wanted, and forgets them. */
    public List<int[]> takeMisses() {
        List<int[]> out = new ArrayList<>(misses);
        misses.clear();
        missed.clear();
        return out;
    }

    /** True when some section was wanted while cache-only and not yet taken. */
    public boolean hasMisses() {
        return !misses.isEmpty();
    }

    public WorldView(ChunkSource source) {
        this.source = source;
        this.size = source.sectionSize();
        this.missing = new SectionData(1);
    }

    public ChunkSource source() {
        return source;
    }

    public BlockTable blocks() {
        return source.blocks();
    }

    public int sectionSize() {
        return size;
    }

    public int minY() {
        return source.minSection() * size;
    }

    public int maxY() {
        return (source.maxSection() + 1) * size - 1;
    }

    private static long key(int cx, int sy, int cz) {
        return (((long) cx & 0x1fffff) << 42) | (((long) sy & 0x1fffff) << 21) | ((long) cz & 0x1fffff);
    }

    /** The section holding (x, y, z), or null when unknown. */
    public SectionData sectionAt(int x, int y, int z) {
        int cx = Math.floorDiv(x, size), sy = Math.floorDiv(y, size), cz = Math.floorDiv(z, size);
        return section(cx, sy, cz);
    }

    /** The section at section coordinates, or null when unknown. */
    public SectionData section(int cx, int sy, int cz) {
        long k = key(cx, sy, cz);
        if (last != null && k == lastKey) return last == missing ? null : last;
        SectionData s = cache.get(k);
        if (s == null) {
            if (cachedOnly) {
                // Off the world thread: never read; note what was wanted, and answer unknown for now.
                if (missed.add(k)) misses.add(new int[] {cx, sy, cz});
                return null;
            }
            SectionData fresh = !spare.isEmpty() ? spare.remove(spare.size() - 1) : pool != null ? pool.take(size) : new SectionData(size);
            if (source.read(cx, sy, cz, fresh)) {
                s = fresh;
                sectionsRead++;
            } else {
                s = missing;
                if (pool != null) pool.give(fresh);
            }
            cache.put(k, s);
        }
        lastKey = k;
        last = s;
        return s == missing ? null : s;
    }

    /**
     * True when the section at section coordinates is already in this view (read, or found unknown), so touching
     * it costs no read. A job prefetches on the world thread until this holds for everything its computation
     * touches, then computes elsewhere on cache hits only.
     */
    public boolean has(int cx, int sy, int cz) {
        return cache.containsKey(key(cx, sy, cz));
    }

    /**
     * For a sliced job: reads at most one section touching the block box (inclusive) that isn't in the view yet,
     * so that a grain holds either one read or work over cached cells, never both. True when none was left to
     * read. Heights outside the world are skipped; a view that never reads (cached only) only notes the miss.
     */
    public boolean prefetch(int x0, int y0, int z0, int x1, int y1, int z1) {
        int sy0 = Math.max(Math.floorDiv(Math.min(y0, y1), size), source.minSection());
        int sy1 = Math.min(Math.floorDiv(Math.max(y0, y1), size), source.maxSection());
        int cx0 = Math.floorDiv(Math.min(x0, x1), size), cx1 = Math.floorDiv(Math.max(x0, x1), size);
        int cz0 = Math.floorDiv(Math.min(z0, z1), size), cz1 = Math.floorDiv(Math.max(z0, z1), size);
        for (int sy = sy0; sy <= sy1; sy++)
            for (int cz = cz0; cz <= cz1; cz++)
                for (int cx = cx0; cx <= cx1; cx++) {
                    if (has(cx, sy, cz)) continue;
                    section(cx, sy, cz);
                    if (has(cx, sy, cz)) return false;
                }
        return true;
    }

    /** Block id, or {@link #UNKNOWN}. */
    public int block(int x, int y, int z) {
        SectionData s = sectionAt(x, y, z);
        if (s == null) return UNKNOWN;
        return s.blocks[s.index(Math.floorMod(x, size), Math.floorMod(y, size), Math.floorMod(z, size))];
    }

    public int fluid(int x, int y, int z) {
        SectionData s = sectionAt(x, y, z);
        if (s == null) return 0;
        return s.fluids[s.index(Math.floorMod(x, size), Math.floorMod(y, size), Math.floorMod(z, size))];
    }

    /** Null for unknown cells. */
    public BlockInfo info(int x, int y, int z) {
        int id = block(x, y, z);
        return id == UNKNOWN ? null : source.blocks().get(id);
    }

    public boolean isKnown(int x, int y, int z) {
        return block(x, y, z) != UNKNOWN;
    }

    /** Open (a player can be here). Unknown cells are not open. */
    public boolean isOpen(int x, int y, int z) {
        int id = block(x, y, z);
        return id != UNKNOWN && source.blocks().get(id).isOpen();
    }

    /** Blocks movement. Unknown cells are not filled either. */
    public boolean isFilled(int x, int y, int z) {
        int id = block(x, y, z);
        return id != UNKNOWN && source.blocks().get(id).blocksMovement;
    }

    public int sectionsRead() {
        return sectionsRead;
    }

    public void clear() {
        if (reuse) {
            for (SectionData s : cache.values()) release(s);
        }
        cache.clear();
        last = null;
    }

    /** With reuse on, dropped sections' buffers are kept for the next reads (up to {@link #MAX_SPARE}). */
    private boolean reuse;
    private final List<SectionData> spare = new ArrayList<>();
    static final int MAX_SPARE = 32;

    /**
     * Reuse dropped sections' buffers for later reads. A section copy is half a megabyte, and allocating one per
     * read makes the game's garbage collector pause (a 5-8 ms step now and then, strict-mode self-test 2026-11-11).
     * Only for a job that keeps no reference to a section after {@link #forget} or {@link #clear}.
     */
    public void reuseBuffers(boolean on) {
        reuse = on;
    }

    private void release(SectionData s) {
        if (s != missing && spare.size() < MAX_SPARE) spare.add(s);
    }

    /** Buffers shared with other jobs ({@link SectionPool}); null for none. */
    private SectionPool pool;

    /**
     * New sections' buffers come from the pool, and {@link #giveBack} returns them. Only for a view whose job keeps
     * no reference to a section once it gives them back (the survey's analysis and stitch, at their end).
     */
    public void usePool(SectionPool p) {
        pool = p;
    }

    /** Gives every cached section's buffer to the pool and empties the view. The view may be used again (it re-reads). */
    public void giveBack() {
        if (pool != null) {
            for (SectionData s : cache.values()) {
                if (s != missing) pool.give(s);
            }
        }
        cache.clear();
        last = null;
    }

    /** Drops one cached section so the next touch re-reads it (after a change). */
    public void forget(int cx, int sy, int cz) {
        SectionData s = cache.remove(key(cx, sy, cz));
        last = null;
        if (reuse && s != null) release(s);
    }
}
