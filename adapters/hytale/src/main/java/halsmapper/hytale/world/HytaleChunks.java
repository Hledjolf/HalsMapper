package halsmapper.hytale.world;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.accessor.SectionReader;
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection;
import com.hypixel.hytale.server.core.universe.world.chunk.section.EnvironmentSection;
import com.hypixel.hytale.server.core.universe.world.chunk.section.FluidSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.SectionData;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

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
    private final EnvironmentSection.ColumnRuns runs = new EnvironmentSection.ColumnRuns();
    /** Concurrent: a section is read without our lock. */
    private final Map<Long, Short> counters = new java.util.concurrent.ConcurrentHashMap<>();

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
        return 0;
    }

    @Override
    public int maxSection() {
        return SECTIONS - 1;
    }

    /** The column holding (cx, cz) is in memory now: the game has its column reference. On the world's thread. */
    public static boolean columnLoaded(ChunkStore cs, int cx, int cz) {
        Ref<ChunkStore> column = cs.getChunkReference(ChunkUtil.indexChunk(cx, cz));
        return column != null && column.isValid();
    }

    /**
     * The one way Hal's Mapper asks the game for a section: the column first, then the section. A build check refuses
     * the game's section load anywhere else. Call it on the world's thread.
     *
     * <p>Why: the game's {@code getChunkSectionReferenceAsync} holds the section's write lock while it hangs a failure
     * handler on the column's load. If that load has already failed (a chunk that can't be read, such as one naming a
     * block a removed mod gave), the handler runs at once, on the calling thread, and waits for the same lock for ever,
     * and the world stops (seen on Hytale 0.8.3: CD-364, WJB-013). A loaded column answers with its reference, so the
     * handler never runs. So here a column that isn't loaded is loaded on its own first (the column load fails cleanly),
     * and its sections are asked for only once it's in, from a new world task.
     *
     * <p>The future fails when the column can't be loaded, and completes with null when the column loaded but is gone
     * again by the time its turn on the world's thread comes. Any flags go to both loads.
     */
    public static CompletableFuture<Ref<ChunkStore>> loadSection(World world, int cx, int sy, int cz, int flags) {
        ChunkStore cs = world.getChunkStore();
        if (columnLoaded(cs, cx, cz)) return cs.getChunkSectionReferenceAsync(cx, sy, cz, flags);
        Executor onWorld = world::execute;
        return cs.getChunkReferenceAsync(ChunkUtil.indexChunk(cx, cz), flags).thenComposeAsync(column ->
            column != null && column.isValid() && columnLoaded(cs, cx, cz)
                ? cs.getChunkSectionReferenceAsync(cx, sy, cz, flags)
                : CompletableFuture.completedFuture(null), onWorld);
    }

    /** {@link #loadSection} for every section of a column, bottom to top. On the world's thread. */
    public static List<CompletableFuture<Ref<ChunkStore>>> loadColumn(World world, int cx, int cz, int flags) {
        List<CompletableFuture<Ref<ChunkStore>>> out = new ArrayList<>(SECTIONS);
        for (int sy = 0; sy < SECTIONS; sy++) out.add(loadSection(world, cx, sy, cz, flags));
        return out;
    }

    static long key(int cx, int sy, int cz) {
        return (((long) cx & 0x1fffff) << 42) | (((long) sy & 0x1fffff) << 21) | ((long) cz & 0x1fffff);
    }

    /**
     * The whole column is in memory. Hytale 0.8.1 keeps sections, not columns: they load in a sphere around each player,
     * so a column at the sphere's edge can be part there. The core reads a loaded column top to bottom, so a part column
     * counts as not loaded, as an unloaded chunk did before.
     */
    @Override
    public boolean isLoaded(int cx, int cz) {
        ChunkStore cs = world.getChunkStore();
        for (int sy = 0; sy < SECTIONS; sy++) {
            Ref<ChunkStore> ref = cs.getChunkSectionReference(cx, sy, cz);
            if (ref == null || !ref.isValid()) return false;
        }
        return true;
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
        // Environments change with height inside a section (a meadow over a cave): each column's own runs. Until 1.1 the
        // section's lowest cell stood for all of them, so ground in the middle of a section had the cave's.
        EnvironmentSection envs = store.getComponent(ref, EnvironmentSection.getComponentType());
        if (envs != null) {
            for (int lz = 0; lz < size; lz++) {
                for (int lx = 0; lx < size; lx++) {
                    envs.readColumnRuns(lx, lz, runs);
                    int y = 0;
                    for (int r = 0; r < runs.getCount() && y < size; r++) {
                        int env = runs.getEnvironmentId(r), top = Math.min(size - 1, runs.getMaxY(r));
                        for (; y <= top; y++) out.env[out.index(lx, y, lz)] = env;
                    }
                }
            }
        }
        return true;
    }

    /**
     * The game's environment id at a cell, read by height from its column's runs; null when its chunk isn't in
     * memory. On the world's thread.
     */
    public String environmentAt(int x, int y, int z) {
        int size = ChunkUtil.SIZE, cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size), sy = Math.floorDiv(y, size);
        if (sy < minSection() || sy > maxSection() || !isLoaded(cx, cz)) return null;
        ChunkStore cs = world.getChunkStore();
        Ref<ChunkStore> ref = cs.getChunkSectionReference(cx, sy, cz);
        if (ref == null || !ref.isValid()) return null;
        EnvironmentSection envs = cs.getStore().getComponent(ref, EnvironmentSection.getComponentType());
        if (envs == null) return null;
        EnvironmentSection.ColumnRuns r = new EnvironmentSection.ColumnRuns();
        envs.readColumnRuns(Math.floorMod(x, size), Math.floorMod(z, size), r);
        int ly = Math.floorMod(y, size);
        for (int i = 0; i < r.getCount(); i++) {
            if (ly <= r.getMaxY(i)) return tables.environments.key(r.getEnvironmentId(i));
        }
        return null;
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
