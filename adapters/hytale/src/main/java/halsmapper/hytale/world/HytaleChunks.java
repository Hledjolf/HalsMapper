package halsmapper.hytale.world;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.accessor.SectionReader;
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection;
import com.hypixel.hytale.server.core.universe.world.chunk.section.FluidSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.SectionData;

import java.util.HashMap;
import java.util.Map;

/**
 * The core's {@link ChunkSource} over one Hytale world. Copies a section's cells into the core's arrays straight
 * from its {@code BlockSection} and {@code FluidSection} components ("copy, then compute"), the fastest of the three
 * ways probe P1 timed (about 0.2 ms a section; HM-005). An all-air section ({@code isSolidAir()}) is answered without
 * reading cells (V1.0 §1.3a). Must be called on the world's thread. Never loads a chunk: a chunk not in memory is
 * unknown (V1.0 §1.3; P1: {@code hasStorageInMemory} is the only reliable test, since an unloaded position reads as
 * air).
 *
 * <p>Each read records the section's {@code getLocalChangeCounter()} (P13, HM-010: it counts only the section's own
 * changes and persists through unload and restarts; the global one also moves when a neighbour changes and resets on
 * unload, giving false dirties). Probe P6 found that another plugin's block
 * writes fire no events, so the counter is the real dirty check ({@link #changedSince}); events are only a fast path.
 */
public final class HytaleChunks implements ChunkSource {
    /**
     * P1: 32-block sections, 10 per column, y 0..319 (HM-005). The game deprecates its fixed column height (it's
     * moving to cubic sections), so this is the one place that reads it.
     */
    @SuppressWarnings("deprecation")
    public static final int SECTIONS = ChunkUtil.HEIGHT_SECTIONS;

    private final World world;
    private final HytaleBlocks tables;
    private final String build;
    private SectionReader reader;
    private final Map<Long, Short> counters = new HashMap<>();

    public HytaleChunks(World world, HytaleBlocks tables, String build) {
        this.world = world;
        this.tables = tables;
        this.build = build;
    }

    public World world() {
        return world;
    }

    private SectionReader reader() {
        if (reader == null) reader = new SectionReader(world.getChunkStore());
        return reader;
    }

    public static int sectionCount() {
        return SECTIONS;
    }

    @Override
    public int sectionSize() {
        return ChunkUtil.SIZE;
    }

    @Override
    public int minSection() {
        return ChunkUtil.MIN_SECTION;
    }

    @Override
    public int maxSection() {
        return ChunkUtil.MIN_SECTION + SECTIONS - 1;
    }

    static long key(int cx, int sy, int cz) {
        return (((long) cx & 0x1fffff) << 42) | (((long) sy & 0x1fffff) << 21) | ((long) cz & 0x1fffff);
    }

    /** P1: in memory exactly when {@code hasStorageInMemory} says so for any cell of the column. */
    @Override
    public boolean isLoaded(int cx, int cz) {
        return reader().hasStorageInMemory(cx * ChunkUtil.SIZE, ChunkUtil.MIN_SECTION * ChunkUtil.SIZE, cz * ChunkUtil.SIZE);
    }

    private BlockSection blockSection(int cx, int sy, int cz) {
        ChunkStore cs = world.getChunkStore();
        Ref<ChunkStore> ref = cs.getChunkSectionReference(cx, sy, cz);
        if (ref == null || !ref.isValid()) return null;
        return cs.getStore().getComponent(ref, BlockSection.getComponentType());
    }

    @Override
    public boolean read(int cx, int sy, int cz, SectionData out) {
        int size = out.size;
        if (sy < minSection() || sy > maxSection()) return false;
        if (!isLoaded(cx, cz)) return false;
        ChunkStore cs = world.getChunkStore();
        Ref<ChunkStore> ref = cs.getChunkSectionReference(cx, sy, cz);
        if (ref == null || !ref.isValid()) return false;
        Store<ChunkStore> store = cs.getStore();
        BlockSection blocks = store.getComponent(ref, BlockSection.getComponentType());
        if (blocks == null) return false;
        out.reset(cx, sy, cz);
        counters.put(key(cx, sy, cz), blocks.getLocalChangeCounter());
        if (!blocks.isSolidAir()) {
            for (int ly = 0; ly < size; ly++) {
                for (int lz = 0; lz < size; lz++) {
                    for (int lx = 0; lx < size; lx++) {
                        out.blocks[out.index(lx, ly, lz)] = blocks.get(ChunkUtil.indexBlock(lx, ly, lz));
                    }
                }
            }
        }
        FluidSection fluids = store.getComponent(ref, FluidSection.getComponentType());
        if (fluids != null && !fluids.isEmpty()) {
            for (int ly = 0; ly < size; ly++) {
                for (int lz = 0; lz < size; lz++) {
                    for (int lx = 0; lx < size; lx++) {
                        int f = fluids.getFluidId(lx, ly, lz);
                        if (f == 0) continue;
                        int i = out.index(lx, ly, lz);
                        out.fluids[i] = f;
                        out.fluidLevel[i] = fluids.getFluidLevel(lx, ly, lz);
                    }
                }
            }
        }
        // Environments are per column in this generator; read at the section's lowest cell and copied up.
        SectionReader r = reader();
        int ox = cx * size, oy = sy * size, oz = cz * size;
        for (int lz = 0; lz < size; lz++) {
            for (int lx = 0; lx < size; lx++) {
                int env = r.getEnvironment(ox + lx, oy, oz + lz);
                if (env == 0) continue;
                for (int ly = 0; ly < size; ly++) out.env[out.index(lx, ly, lz)] = env;
            }
        }
        return true;
    }

    /**
     * True when the section has changed since this source last read it (its change counter moved), or it was read
     * before and is gone now. False for sections never read, and for unchanged ones.
     */
    public boolean changedSince(int cx, int sy, int cz) {
        Short before = counters.get(key(cx, sy, cz));
        if (before == null) return false;
        BlockSection b = blockSection(cx, sy, cz);
        return b == null || b.getLocalChangeCounter() != before;
    }

    /** Sections this source has read, as (cx, sy, cz) keys; for revalidation sweeps. */
    public Iterable<Long> readSections() {
        return new java.util.ArrayList<>(counters.keySet());
    }

    public static int keyX(long k) {
        return signed21((int) (k >>> 42));
    }

    public static int keyY(long k) {
        return signed21((int) (k >>> 21));
    }

    public static int keyZ(long k) {
        return signed21((int) k);
    }

    private static int signed21(int v) {
        v &= 0x1fffff;
        return (v & 0x100000) != 0 ? v | ~0x1fffff : v;
    }

    @Override
    public BlockTable blocks() {
        return tables.blocks;
    }

    @Override
    public NameTable fluids() {
        return tables.fluids;
    }

    @Override
    public NameTable environments() {
        return tables.environments;
    }

    @Override
    public String build() {
        return build;
    }
}
