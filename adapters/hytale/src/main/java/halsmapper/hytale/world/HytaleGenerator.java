package halsmapper.hytale.world;

import com.hypixel.hytale.component.Holder;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.section.FluidSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.worldgen.GeneratedBlockChunk;
import com.hypixel.hytale.server.core.universe.world.worldgen.GeneratedChunk;
import com.hypixel.hytale.server.core.universe.world.worldgen.GeneratedChunkSection;
import com.hypixel.hytale.server.core.universe.world.worldgen.IWorldGen;
import halsmapper.core.dnc.BaselineColumn;
import halsmapper.core.dnc.GeneratorSource;
import halsmapper.core.world.SectionData;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * The core's {@link GeneratorSource} over the world's own generator (design V1.0 §6.1): asks
 * {@code IWorldGen.generate} for a chunk's original column, which comes back as a separate object, never written
 * into the world. The answer is asynchronous; the core polls tickets on the world thread.
 *
 * <p>Probe P2 (HM-005): the default world's legacy generator reproduces untouched chunks block for block, in 20-47 ms
 * a chunk, with no side effects. The call is the server's own ({@code ChunkGrid.generateColumnHolder}).
 * Probe P2b: the save records version 0.0.0 and no older versions are installed, so no version is reported and
 * step 0 of the baseline check stays dormant ({@link #VERSION_NOTE}); the deep-block trust check (step 2) catches a
 * changed generator.
 */
public final class HytaleGenerator implements GeneratorSource {
    /** Logged once at boot. */
    public static final String VERSION_NOTE = "world generation records no usable version (0.0.0, none older installed): "
        + "change reports rely on the deep-block trust check";

    private final World world;
    private final int size;
    private final Map<Integer, Pending> tickets = new HashMap<>();
    private int next;

    private static final class Pending {
        final int cx;
        final int cz;
        final CompletableFuture<BaselineColumn> future;

        Pending(int cx, int cz, CompletableFuture<BaselineColumn> future) {
            this.cx = cx;
            this.cz = cz;
            this.future = future;
        }
    }

    public HytaleGenerator(World world) {
        this.world = world;
        this.size = ChunkUtil.SIZE;
    }

    /** P2b: nothing to compare yet (HM-005). */
    @Override
    public String currentVersion() {
        return null;
    }

    /** P2b: nor what the save records. */
    @Override
    public String recordedVersion() {
        return null;
    }

    @Override
    public boolean canGenerateWith(String version) {
        return version == null;
    }

    /**
     * P2 (HM-005): the world seed cast to int, the chunk index, chunk x and z; the "still needed" predicate may be
     * null (the server passes null); the last argument is a load priority, so a constant works.
     */
    @Override
    public int request(int cx, int cz, String version) {
        if (version != null) return -1;
        IWorldGen gen = world.getChunkStore().getGenerator();
        if (gen == null) return -1;
        long seed = world.getWorldConfig().getSeed();
        CompletableFuture<GeneratedChunk> f;
        try {
            f = gen.generate((int) seed, ChunkUtil.indexChunk(cx, cz), cx, cz, null, idx -> 0f);
        } catch (RuntimeException e) {
            return -1;
        }
        int id = next++;
        // The cell-by-cell copy runs where the generator finishes, off the world thread: on the world thread it took
        // 150 ms a column (survey smoke run, 2026-11-10). The generated chunk is its own object, not in the world.
        tickets.put(id, new Pending(cx, cz, f.thenApply(g -> g == null || g.getBlockChunk() == null
            ? BaselineColumn.failed(cx, cz, "generator gave nothing") : copy(cx, cz, g))));
        return id;
    }

    @Override
    public BaselineColumn poll(int ticket) {
        Pending p = tickets.get(ticket);
        if (p == null) return BaselineColumn.failed(0, 0, "unknown ticket");
        if (!p.future.isDone()) return BaselineColumn.pending(p.cx, p.cz);
        try {
            BaselineColumn c = p.future.getNow(null);
            return c == null ? BaselineColumn.failed(p.cx, p.cz, "generator gave nothing") : c;
        } catch (RuntimeException e) {
            return BaselineColumn.failed(p.cx, p.cz, "generator failed: " + e.getMessage());
        }
    }

    /**
     * P2 (HM-005): {@code GeneratedBlockChunk.getBlock} takes local x and z and world y. Fluids come from the
     * generated sections' {@code FluidSection}s; the change report compares them only when asked, because live lava
     * is placed after generation and never matches.
     */
    private BaselineColumn copy(int cx, int cz, GeneratedChunk g) {
        GeneratedBlockChunk chunk = g.getBlockChunk();
        Holder<ChunkStore>[] sections = g.getSections();
        BaselineColumn col = BaselineColumn.ready(cx, cz);
        for (int s = 0; s < HytaleChunks.sectionCount(); s++) {
            int sy = ChunkUtil.MIN_SECTION + s;
            GeneratedChunkSection sec = chunk.getSection(s);
            FluidSection fs0 = sections == null || s >= sections.length || sections[s] == null ? null
                : sections[s].getComponent(FluidSection.getComponentType());
            boolean airOnly = (sec == null || sec.isSolidAir()) && (fs0 == null || fs0.isEmpty());
            // An all-air section is left out: a missing section reads as air (BaselineColumn), and it saves 0.4 MB.
            if (airOnly) continue;
            SectionData d = new SectionData(size);
            d.reset(cx, sy, cz);
            if (sec != null && !sec.isSolidAir()) {
                int oy = sy * size;
                for (int ly = 0; ly < size; ly++) {
                    for (int lz = 0; lz < size; lz++) {
                        for (int lx = 0; lx < size; lx++) d.blocks[d.index(lx, ly, lz)] = chunk.getBlock(lx, oy + ly, lz);
                    }
                }
            }
            FluidSection fs = sections == null || s >= sections.length || sections[s] == null ? null
                : sections[s].getComponent(FluidSection.getComponentType());
            if (fs != null && !fs.isEmpty()) {
                for (int ly = 0; ly < size; ly++) {
                    for (int lz = 0; lz < size; lz++) {
                        for (int lx = 0; lx < size; lx++) {
                            int f = fs.getFluidId(lx, ly, lz);
                            if (f == 0) continue;
                            int i = d.index(lx, ly, lz);
                            d.fluids[i] = f;
                            d.fluidLevel[i] = fs.getFluidLevel(lx, ly, lz);
                        }
                    }
                }
            }
            col.put(d);
        }
        return col;
    }

    @Override
    public void release(int ticket) {
        Pending p = tickets.remove(ticket);
        if (p != null && !p.future.isDone()) p.future.cancel(false);
    }
}
