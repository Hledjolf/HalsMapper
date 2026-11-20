package halsmapper.core.survey;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.SectionData;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Copies of sections, taken on the game thread, read back as a {@link ChunkSource} by the analysis on a worker
 * ("copy, then compute", V1.1 §2.9.3). Stored compactly: block, fluid and environment ids as shorts, and all-air
 * sections as nothing at all, so a chunk and its halo (nine columns) stay a few megabytes.
 *
 * <p>Once handed to a worker a snapshot must not change; {@link #copy()} gives the job's own copy of the map (the
 * section arrays themselves are never written after they're taken).
 */
public final class Snapshot implements ChunkSource {
    /** One copied section. Null arrays mean all zero. */
    static final class Compact {
        final short[] blocks;
        final short[] fluids;
        final byte[] levels;
        final short[] env;

        Compact(short[] blocks, short[] fluids, byte[] levels, short[] env) {
            this.blocks = blocks;
            this.fluids = fluids;
            this.levels = levels;
            this.env = env;
        }

        /** Compacts a section; null when it's all air (id 0) with no fluid or environment. */
        static Compact of(SectionData s) {
            int n = s.volume();
            boolean anyBlock = false, anyFluid = false, anyEnv = false;
            for (int i = 0; i < n; i++) {
                if (s.blocks[i] != 0) anyBlock = true;
                if (s.fluids[i] != 0) anyFluid = true;
                if (s.env[i] != 0) anyEnv = true;
            }
            if (!anyBlock && !anyFluid && !anyEnv) return null;
            short[] b = null, f = null, e = null;
            byte[] l = null;
            if (anyBlock) {
                b = new short[n];
                for (int i = 0; i < n; i++) b[i] = (short) s.blocks[i];
            }
            if (anyFluid) {
                f = new short[n];
                l = new byte[n];
                for (int i = 0; i < n; i++) {
                    f[i] = (short) s.fluids[i];
                    l[i] = s.fluidLevel[i];
                }
            }
            if (anyEnv) {
                e = new short[n];
                for (int i = 0; i < n; i++) e[i] = (short) s.env[i];
            }
            return new Compact(b, f, l, e);
        }
    }

    private final int size, minS, maxS;
    private final BlockTable blocks;
    private final NameTable fluids;
    private final NameTable envs;
    private final Set<Long> columns = new HashSet<>();
    /** Present key with a null value: an all-air section. */
    private final Map<Long, Compact> sections = new HashMap<>();

    public Snapshot(int size, int minSection, int maxSection, BlockTable blocks, NameTable fluids, NameTable envs) {
        this.size = size;
        this.minS = minSection;
        this.maxS = maxSection;
        this.blocks = blocks;
        this.fluids = fluids;
        this.envs = envs;
    }

    /** An empty snapshot shaped like a world. */
    public static Snapshot like(ChunkSource src) {
        return new Snapshot(src.sectionSize(), src.minSection(), src.maxSection(), src.blocks(), src.fluids(), src.environments());
    }

    static long colKey(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    static long secKey(int cx, int sy, int cz) {
        return (((long) cx & 0x1fffff) << 42) | (((long) sy & 0x1fffff) << 21) | ((long) cz & 0x1fffff);
    }

    /** Stores a copied section (its column counts as known once {@link #markColumn} is called). */
    public void put(SectionData s) {
        sections.put(secKey(s.cx, s.sy, s.cz), Compact.of(s));
    }

    void putCompact(int cx, int sy, int cz, Compact c) {
        sections.put(secKey(cx, sy, cz), c);
    }

    /**
     * Keeps a section as it is (no compaction): for a generator copy, which is already a private object, so the
     * world thread doesn't spend time compacting it.
     */
    void putRaw(SectionData s) {
        raw.put(secKey(s.cx, s.sy, s.cz), s);
    }

    private final Map<Long, SectionData> raw = new HashMap<>();

    Compact compact(int cx, int sy, int cz) {
        return sections.get(secKey(cx, sy, cz));
    }

    boolean hasSection(int cx, int sy, int cz) {
        return sections.containsKey(secKey(cx, sy, cz));
    }

    /** The column is complete: reads of it answer, sections never put read as air. */
    public void markColumn(int cx, int cz) {
        columns.add(colKey(cx, cz));
    }

    public boolean hasColumn(int cx, int cz) {
        return columns.contains(colKey(cx, cz));
    }

    /** A separate snapshot sharing the (never written) section arrays. */
    public Snapshot copy() {
        Snapshot s = new Snapshot(size, minS, maxS, blocks, fluids, envs);
        s.columns.addAll(columns);
        s.sections.putAll(sections);
        s.raw.putAll(raw);
        return s;
    }

    @Override public int sectionSize() { return size; }
    @Override public int minSection() { return minS; }
    @Override public int maxSection() { return maxS; }

    @Override
    public boolean isLoaded(int cx, int cz) {
        return columns.contains(colKey(cx, cz));
    }

    @Override
    public boolean read(int cx, int sy, int cz, SectionData out) {
        if (!isLoaded(cx, cz) || sy < minS || sy > maxS) return false;
        SectionData r = raw.get(secKey(cx, sy, cz));
        if (r != null) {
            out.copyFrom(r);
            return true;
        }
        out.reset(cx, sy, cz);
        Compact c = sections.get(secKey(cx, sy, cz));
        if (c == null) return true;
        int n = out.volume();
        if (c.blocks != null) for (int i = 0; i < n; i++) out.blocks[i] = c.blocks[i] & 0xffff;
        if (c.fluids != null) {
            for (int i = 0; i < n; i++) {
                out.fluids[i] = c.fluids[i] & 0xffff;
                out.fluidLevel[i] = c.levels[i];
            }
        }
        if (c.env != null) for (int i = 0; i < n; i++) out.env[i] = c.env[i] & 0xffff;
        return true;
    }

    @Override public BlockTable blocks() { return blocks; }
    @Override public NameTable fluids() { return fluids; }
    @Override public NameTable environments() { return envs; }
    @Override public String build() { return "snapshot"; }
}
