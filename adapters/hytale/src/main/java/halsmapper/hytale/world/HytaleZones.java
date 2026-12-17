package halsmapper.hytale.world;

import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.worldgen.IWorldGen;
import com.hypixel.hytale.builtin.worldgen.chunk.ChunkGenerator;
import com.hypixel.hytale.builtin.worldgen.chunk.ZoneBiomeResult;
import halsmapper.core.network.SurfaceZones;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The survey's zones and biomes (V1.2 §1.7, HM-006 P12) for the records' Surface part: the world generator's
 * {@code getZoneBiomeResultAt}, asked on the world's thread and polled, never waited on (the generator answers on
 * its own thread). Names, not ids: the zone's enum-like name ({@code Zone1_Tier1}) and the biome's name
 * ({@code Forest_Oak}), stable across boots. Without the legacy generator every answer is {@link #UNKNOWN}, and
 * the records keep the zone the terrain's environment gives.
 */
public final class HytaleZones implements SurfaceZones {
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** Lookups nobody polled for this long (a cancelled survey job's) are dropped. */
    private static final long ABANDON_NANOS = TimeUnit.SECONDS.toNanos(60);

    private final ChunkGenerator gen;
    private final int seed;
    private final Map<Long, CompletableFuture<ZoneBiomeResult>> pending = new HashMap<>();
    private final Map<Long, Long> since = new HashMap<>();

    public HytaleZones(World world) {
        IWorldGen g = world.getChunkStore().getGenerator();
        this.gen = g instanceof ChunkGenerator ? (ChunkGenerator) g : null;
        this.seed = (int) world.getWorldConfig().getSeed();
    }

    /** True when the world has the legacy generator (else every answer is unknown). */
    public boolean available() {
        return gen != null;
    }

    @Override
    @SuppressWarnings("removal") // HM-006: ChunkGenerator.execute is deprecated, but it's the only way in.
    public synchronized String[] zoneBiome(int x, int z) {
        if (gen == null) return UNKNOWN;
        long key = ((long) x << 32) ^ (z & 0xffffffffL);
        long now = System.nanoTime();
        CompletableFuture<ZoneBiomeResult> f = pending.get(key);
        if (f == null) {
            if (pending.size() > 1024) sweep(now);
            try {
                f = GameWork.bound(gen, () -> gen.getZoneBiomeResultAt(seed, x, z));
            } catch (Exception e) {
                return UNKNOWN;
            }
            pending.put(key, f);
            since.put(key, now);
            return PENDING;
        }
        if (!f.isDone()) {
            if (now - since.get(key) < WAIT_NANOS) return PENDING;
            f.cancel(true);
        }
        pending.remove(key);
        since.remove(key);
        String[] c = HytaleSurface.cellOf(f);
        return c.length < 2 ? UNKNOWN : c;
    }

    private void sweep(long now) {
        Iterator<Map.Entry<Long, Long>> it = since.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, Long> e = it.next();
            if (now - e.getValue() < ABANDON_NANOS) continue;
            CompletableFuture<ZoneBiomeResult> f = pending.remove(e.getKey());
            if (f != null) f.cancel(true);
            it.remove();
        }
    }
}
