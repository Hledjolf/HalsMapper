package halsmapper.hytale.world;

import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.worldgen.IWorldGen;
import com.hypixel.hytale.builtin.worldgen.chunk.ChunkGenerator;
import com.hypixel.hytale.builtin.worldgen.chunk.ZoneBiomeResult;
import com.hypixel.hytale.builtin.worldgen.container.UniquePrefabContainer;
import halsmapper.core.directions.SurfaceSource;
import halsmapper.core.directions.WorldSurface;
import halsmapper.core.geom.Pos;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The surface for overland legs (design V1.2 §1.7, HM-006 P12): heights and surface fluid from the chunks (through
 * {@link WorldSurface}), zone and biome from the world's generator per 8x8-column cell, and the generator's
 * one-of-a-kind prefabs as landmarks. Without the legacy generator, zone and biome answer null and there are no
 * landmarks; the overland planner then works from the terrain alone.
 */
public final class HytaleSurface implements SurfaceSource {
    private static final int CELL = 8;

    private final WorldSurface terrain;
    private final ChunkGenerator gen;
    private final int seed;
    private final Map<Long, String[]> cells = new HashMap<>();
    private List<Landmark> landmarks;

    public HytaleSurface(World world, WorldView view) {
        this.terrain = new WorldSurface(view);
        IWorldGen g = world.getChunkStore().getGenerator();
        this.gen = g instanceof ChunkGenerator ? (ChunkGenerator) g : null;
        this.seed = (int) world.getWorldConfig().getSeed();
    }

    @Override
    public int ground(int x, int z) {
        return terrain.ground(x, z);
    }

    @Override
    public int top(int x, int z) {
        return terrain.top(x, z);
    }

    @Override
    public String surfaceFluid(int x, int z) {
        return terrain.surfaceFluid(x, z);
    }

    @Override
    public String zone(int x, int z) {
        String[] c = cell(x, z);
        return c == null ? terrain.zone(x, z) : c[0];
    }

    @Override
    public String biome(int x, int z) {
        String[] c = cell(x, z);
        return c == null ? null : c[1];
    }

    /** A generator lookup still running, so a sliced job can poll it instead of waiting (HM: strict-mode grains). */
    private final Map<Long, CompletableFuture<ZoneBiomeResult>> pending = new HashMap<>();
    private final Map<Long, Long> pendingSince = new HashMap<>();
    private CompletableFuture<UniquePrefabContainer.UniquePrefabEntry[]> pendingLandmarks;
    private long landmarksSince;
    private static final long CELL_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long LANDMARKS_WAIT_NANOS = TimeUnit.SECONDS.toNanos(10);

    private static long cellKey(int x, int z) {
        int kx = Math.floorDiv(x, CELL), kz = Math.floorDiv(z, CELL);
        return ((long) kx << 32) ^ (kz & 0xffffffffL);
    }

    /**
     * For the sliced overland plan: the terrain's heightmaps a section read per call, then the zone and biome
     * lookup started on the generator's thread and polled, never waited on (it used to block the world's thread for
     * as long as the generator took, up to 5 s a cell; a hunt's overland step took 132-158 ms, 2026-11-10).
     */
    @Override
    @SuppressWarnings("removal") // HM-006: ChunkGenerator.execute is deprecated, but it's the only way in.
    public boolean ready(int x, int z) {
        if (!terrain.ready(x, z)) return false;
        if (gen == null) return true;
        long key = cellKey(x, z);
        if (cells.containsKey(key)) return true;
        CompletableFuture<ZoneBiomeResult> f = pending.get(key);
        long now = System.nanoTime();
        if (f == null) {
            int kx = Math.floorDiv(x, CELL), kz = Math.floorDiv(z, CELL);
            int cx = kx * CELL + CELL / 2, cz = kz * CELL + CELL / 2;
            try {
                f = GameWork.bound(gen, () -> gen.getZoneBiomeResultAt(seed, cx, cz));
            } catch (Exception e) {
                cells.put(key, new String[0]);
                return true;
            }
            pending.put(key, f);
            pendingSince.put(key, now);
            return false;
        }
        if (!f.isDone()) {
            if (now - pendingSince.get(key) < CELL_WAIT_NANOS) return false;
            f.cancel(true);
        }
        pending.remove(key);
        pendingSince.remove(key);
        cells.put(key, cellOf(f));
        return true;
    }

    /** {zone, biome} from a finished lookup, or an empty array when it failed. */
    static String[] cellOf(CompletableFuture<ZoneBiomeResult> f) {
        try {
            ZoneBiomeResult r = f.getNow(null);
            String zone = r == null || r.getZoneResult() == null || r.getZoneResult().getZone() == null ? null : r.getZoneResult().getZone().name();
            String biome = r == null || r.getBiome() == null ? null : r.getBiome().getName();
            return new String[] {zone, biome};
        } catch (Exception e) {
            return new String[0];
        }
    }

    /** Like {@link #ready}: the generator's unique prefabs asked for once, then polled. */
    @Override
    @SuppressWarnings("removal")
    public boolean landmarksReady() {
        if (landmarks != null) return true;
        if (gen == null) {
            landmarks = new ArrayList<>();
            return true;
        }
        long now = System.nanoTime();
        if (pendingLandmarks == null) {
            try {
                pendingLandmarks = GameWork.bound(gen, () -> gen.getUniquePrefabs(seed));
            } catch (Exception e) {
                landmarks = new ArrayList<>();
                return true;
            }
            landmarksSince = now;
            return false;
        }
        if (!pendingLandmarks.isDone()) {
            if (now - landmarksSince < LANDMARKS_WAIT_NANOS) return false;
            pendingLandmarks.cancel(true);
        }
        UniquePrefabContainer.UniquePrefabEntry[] all;
        try {
            all = pendingLandmarks.getNow(null);
        } catch (Exception e) {
            all = null;
        }
        pendingLandmarks = null;
        landmarks = landmarksOf(all);
        return true;
    }

    /** {zone, biome} at the cell's centre; null without the legacy generator or when the lookup fails. */
    @SuppressWarnings("removal") // HM-006: ChunkGenerator.execute is deprecated, but it's the only way in.
    private String[] cell(int x, int z) {
        if (gen == null) return null;
        int kx = Math.floorDiv(x, CELL), kz = Math.floorDiv(z, CELL);
        long key = ((long) kx << 32) ^ (kz & 0xffffffffL);
        String[] c = cells.get(key);
        if (c != null) return c.length == 0 ? null : c;
        int cx = kx * CELL + CELL / 2, cz = kz * CELL + CELL / 2;
        try {
            CompletableFuture<ZoneBiomeResult> f = pending.remove(key);
            pendingSince.remove(key);
            if (f == null) f = GameWork.bound(gen, () -> gen.getZoneBiomeResultAt(seed, cx, cz));
            f.get(5, TimeUnit.SECONDS);
            c = cellOf(f);
        } catch (Exception e) {
            c = new String[0];
        }
        cells.put(key, c);
        return c.length == 0 ? null : c;
    }

    @Override
    public List<Landmark> landmarks(int minX, int minZ, int maxX, int maxZ) {
        if (landmarks == null) landmarks = loadLandmarks();
        List<Landmark> out = new ArrayList<>();
        for (Landmark l : landmarks) {
            if (l.pos.x >= minX && l.pos.x <= maxX && l.pos.z >= minZ && l.pos.z <= maxZ) out.add(l);
        }
        return out;
    }

    @SuppressWarnings("removal")
    private List<Landmark> loadLandmarks() {
        List<Landmark> out = new ArrayList<>();
        if (gen == null) return out;
        try {
            CompletableFuture<UniquePrefabContainer.UniquePrefabEntry[]> f = pendingLandmarks;
            pendingLandmarks = null;
            if (f == null) f = GameWork.bound(gen, () -> gen.getUniquePrefabs(seed));
            return landmarksOf(f.get(10, TimeUnit.SECONDS));
        } catch (Exception e) {
            // No landmarks: the planner uses terrain features and bearings.
            return out;
        }
    }

    private static List<Landmark> landmarksOf(UniquePrefabContainer.UniquePrefabEntry[] all) {
        List<Landmark> out = new ArrayList<>();
        if (all == null) return out;
        for (UniquePrefabContainer.UniquePrefabEntry u : all) {
            if (u == null || u.getPosition() == null) continue;
            Pos p = new Pos(u.getPosition().x, u.getPosition().y, u.getPosition().z);
            out.add(new Landmark(words(u.getName()), p, u.getHighBoundY() > u.getLowBoundY() ? p.y + u.getHighBoundY() : p.y));
        }
        return out;
    }

    /** "Monument_Tower_01" to "the monument tower". */
    static String words(String name) {
        if (name == null) return "the landmark";
        String base = name.substring(name.lastIndexOf('/') + 1);
        StringBuilder b = new StringBuilder("the");
        for (String part : base.split("_")) {
            if (part.isEmpty() || Character.isDigit(part.charAt(0))) continue;
            b.append(' ').append(part.toLowerCase(Locale.ROOT));
        }
        return b.length() == 3 ? "the landmark" : b.toString();
    }
}
