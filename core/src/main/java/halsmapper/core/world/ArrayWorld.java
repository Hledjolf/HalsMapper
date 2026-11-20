package halsmapper.core.world;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * A synthetic world held in memory: for tests, conformance cases and fixtures replayed from disk. Sections
 * that were never written read as air. Chunks are loaded once anything in them is written, or by
 * {@link #load}; {@link #unload} makes them unknown again.
 */
public final class ArrayWorld implements ChunkSource {
    private final int size;
    private final int minSection;
    private final int maxSection;
    private final BlockTable blocks;
    private final NameTable fluids = new NameTable();
    private final NameTable environments = new NameTable();
    private final Map<Long, SectionData> sections = new HashMap<>();
    private final Set<Long> loaded = new HashSet<>();
    private String build = "test";

    public ArrayWorld(BlockTable blocks, int sectionSize, int minSection, int maxSection) {
        this.blocks = blocks;
        this.size = sectionSize;
        this.minSection = minSection;
        this.maxSection = maxSection;
    }

    /** 32-block sections, sections 0..3 (y 0..127): enough for most synthetic worlds. */
    public static ArrayWorld standard(BlockTable blocks) {
        return new ArrayWorld(blocks, 32, 0, 3);
    }

    public static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    private static long sectionKey(int cx, int sy, int cz) {
        return (((long) cx & 0x1fffff) << 42) | (((long) sy & 0x1fffff) << 21) | ((long) cz & 0x1fffff);
    }

    public void setBuild(String build) {
        this.build = build;
    }

    public void load(int cx, int cz) {
        loaded.add(chunkKey(cx, cz));
    }

    public void unload(int cx, int cz) {
        loaded.remove(chunkKey(cx, cz));
    }

    private SectionData section(int x, int y, int z, boolean create) {
        int cx = Math.floorDiv(x, size), sy = Math.floorDiv(y, size), cz = Math.floorDiv(z, size);
        if (sy < minSection || sy > maxSection) {
            if (create) throw new IllegalArgumentException("y " + y + " outside the world");
            return null;
        }
        long k = sectionKey(cx, sy, cz);
        SectionData s = sections.get(k);
        if (s == null && create) {
            s = new SectionData(size);
            s.reset(cx, sy, cz);
            sections.put(k, s);
            loaded.add(chunkKey(cx, cz));
        }
        return s;
    }

    private int local(SectionData s, int x, int y, int z) {
        return s.index(Math.floorMod(x, size), Math.floorMod(y, size), Math.floorMod(z, size));
    }

    public void set(int x, int y, int z, int blockId) {
        SectionData s = section(x, y, z, true);
        s.blocks[local(s, x, y, z)] = blockId;
    }

    public void set(int x, int y, int z, String key) {
        set(x, y, z, blocks.id(key));
    }

    /** Fills the inclusive box with one block. */
    public void fill(int x0, int y0, int z0, int x1, int y1, int z1, int blockId) {
        for (int y = Math.min(y0, y1); y <= Math.max(y0, y1); y++)
            for (int z = Math.min(z0, z1); z <= Math.max(z0, z1); z++)
                for (int x = Math.min(x0, x1); x <= Math.max(x0, x1); x++) set(x, y, z, blockId);
    }

    public void fill(int x0, int y0, int z0, int x1, int y1, int z1, String key) {
        fill(x0, y0, z0, x1, y1, z1, blocks.id(key));
    }

    public void setFluid(int x, int y, int z, String fluidKey, int level) {
        SectionData s = section(x, y, z, true);
        int i = local(s, x, y, z);
        s.fluids[i] = fluids.add(fluidKey);
        s.fluidLevel[i] = (byte) level;
    }

    public void setEnvironment(int x, int y, int z, String envKey) {
        SectionData s = section(x, y, z, true);
        s.env[local(s, x, y, z)] = environments.add(envKey);
    }

    /** Block id at a world position: air for unwritten sections, -1 outside the world. */
    public int get(int x, int y, int z) {
        int sy = Math.floorDiv(y, size);
        if (sy < minSection || sy > maxSection) return -1;
        SectionData s = section(x, y, z, false);
        return s == null ? 0 : s.blocks[local(s, x, y, z)];
    }

    @Override public int sectionSize() { return size; }
    @Override public int minSection() { return minSection; }
    @Override public int maxSection() { return maxSection; }

    @Override
    public boolean isLoaded(int cx, int cz) {
        return loaded.contains(chunkKey(cx, cz));
    }

    @Override
    public boolean read(int cx, int sy, int cz, SectionData out) {
        if (!isLoaded(cx, cz) || sy < minSection || sy > maxSection) return false;
        SectionData s = sections.get(sectionKey(cx, sy, cz));
        if (s == null) {
            out.reset(cx, sy, cz);
        } else {
            out.copyFrom(s);
        }
        return true;
    }

    @Override public BlockTable blocks() { return blocks; }
    @Override public NameTable fluids() { return fluids; }
    @Override public NameTable environments() { return environments; }
    @Override public String build() { return build; }
}
