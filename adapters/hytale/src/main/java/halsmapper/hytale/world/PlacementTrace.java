package halsmapper.hytale.world;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.prefab.PrefabRotation;
import com.hypixel.hytale.server.core.prefab.selection.buffer.PrefabBufferCall;
import com.hypixel.hytale.server.core.prefab.selection.buffer.impl.IPrefabBuffer;
import com.hypixel.hytale.server.core.prefab.selection.buffer.impl.PrefabBuffer;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.worldgen.GeneratedChunk;
import com.hypixel.hytale.builtin.worldgen.biome.Biome;
import com.hypixel.hytale.builtin.worldgen.biome.CustomBiome;
import com.hypixel.hytale.builtin.worldgen.cave.Cave;
import com.hypixel.hytale.builtin.worldgen.cave.CaveType;
import com.hypixel.hytale.builtin.worldgen.cave.element.CaveNode;
import com.hypixel.hytale.builtin.worldgen.cave.shape.PrefabCaveNodeShape;
import com.hypixel.hytale.builtin.worldgen.chunk.ChunkGenerator;
import com.hypixel.hytale.builtin.worldgen.chunk.ChunkGeneratorExecution;
import com.hypixel.hytale.builtin.worldgen.chunk.populator.CavePopulator;
import com.hypixel.hytale.builtin.worldgen.chunk.populator.PrefabPopulator;
import com.hypixel.hytale.builtin.worldgen.container.UniquePrefabContainer.UniquePrefabEntry;
import com.hypixel.hytale.builtin.worldgen.loader.WorldGenPrefabSupplier;
import com.hypixel.hytale.builtin.worldgen.prefab.PrefabLoadingCache;
import com.hypixel.hytale.builtin.worldgen.prefab.PrefabPasteUtil;
import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.placements.Placement;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The world's own (older) generator beside it, asked which prefabs it puts in a chunk (V1.1 §2.9.11 a; Proscenium's
 * {@code PrefabTrace}, brought across, PRO-021). Each prefab it hands out says when it's pasted; nothing else differs:
 * the ground isn't made and the world never hears of it. Also the generator's ground height, for {@code column_shifts}
 * and {@code underground}, and the prefab's own blocks, for integrity at the anchor.
 */
public final class PlacementTrace extends ChunkGenerator {
    /** One question, as it's being answered. */
    private record Asked(List<Placement> found, ArrayDeque<Placement> within) {}

    private final int seed;
    private final Map<String, String> names = new ConcurrentHashMap<>();
    /** Each prefab's real buffer by name, for integrity. */
    private final Map<String, IPrefabBuffer> buffers = new ConcurrentHashMap<>();
    private final ThreadLocal<Asked> asked = new ThreadLocal<>();
    /** The cave being populated, while the caves are (probe P18 only). */
    private record InCave(Cave cave, String id) {}
    private final ThreadLocal<InCave> inCave = new ThreadLocal<>();
    /**
     * Probe P18: what the generator said each placement belongs to, by its key ({@code cave=...;node=...;biome=...}).
     * Null, and nothing noted, unless a probe turns it on.
     */
    private volatile Map<String, String> facts;
    /**
     * The world generator's own cache, so each prefab is loaded once for both (a second cache of its own doubled the
     * prefabs in memory: a 2 GB test server ran out). Ours only wraps what it hands out.
     */
    private final PrefabLoadingCache shared;
    private final PrefabLoadingCache cache = new PrefabLoadingCache() {
        @Override
        public IPrefabBuffer getPrefabAccessor(WorldGenPrefabSupplier s) {
            String n = name(s);
            IPrefabBuffer real = shared.getPrefabAccessor(s);
            buffers.putIfAbsent(n, real);
            return new Buffer(n, real);
        }
    };

    private PlacementTrace(ChunkGenerator like, int seed) {
        super(like.getZonePatternProvider());
        this.seed = seed;
        this.shared = like.getPrefabLoadingCache();
    }

    /**
     * The generator's data, for the store's key: its zones by name. Hytale 0.8.1's generator no longer says which folder
     * it was read from.
     */
    public String data() {
        StringBuilder b = new StringBuilder();
        for (com.hypixel.hytale.builtin.worldgen.zone.Zone z : getZonePatternProvider().getZones()) b.append(z.name()).append(',');
        return b.toString();
    }

    /** Runs {@code body} with this generator bound to the thread, on the game's work pool (for probes). */
    public <T> CompletableFuture<T> onGenerator(java.util.function.Supplier<T> body) {
        return run(body);
    }

    /** Runs {@code body} with this generator bound to the thread, on the game's work pool. */
    private <T> CompletableFuture<T> run(java.util.function.Supplier<T> body) {
        return GameWork.bound(this, body);
    }

    /** Null where the world's generator isn't the older one (§2.9.11 g). */
    public static PlacementTrace of(World w) {
        return w.getChunkStore().getGenerator() instanceof ChunkGenerator g ? new PlacementTrace(g, (int) w.getWorldConfig().getSeed()) : null;
    }

    /** Probe P18: note what the generator says each placement belongs to into {@code sink} (null stops). */
    public void noteFacts(Map<String, String> sink) {
        facts = sink;
    }

    /** As the game's, noting which cave is being populated while facts are noted. */
    @Override
    public Cave getCave(CaveType type, int seed, int x, int z) {
        Cave c = super.getCave(type, seed, x, z);
        if (facts != null && asked.get() != null) inCave.set(c == null ? null : new InCave(c, type.getName() + "@" + x + "," + z));
        return c;
    }

    /** {@code [cave=<type>@<x>,<z>;node=<type>|scattered;]biome=<name>[;custom]}. */
    private String fact(int x, int y, int z) {
        StringBuilder b = new StringBuilder();
        InCave in = inCave.get();
        if (in != null) {
            b.append("cave=").append(in.id).append(";node=");
            String node = "scattered";
            CaveNode[] nodes = in.cave.getCaveNodes(ChunkUtil.indexChunk(x >> 5, z >> 5));
            if (nodes != null) for (CaveNode n : nodes) {
                if (n.getShape() instanceof PrefabCaveNodeShape s && Math.abs(Math.floor(s.getO().x()) - x) <= 1
                    && Math.abs(Math.floor(s.getO().y()) - y) <= 1 && Math.abs(Math.floor(s.getO().z()) - z) <= 1) {
                    node = n.getCaveNodeType().getName();
                    break;
                }
            }
            b.append(node).append(';');
        }
        Biome bi = getZoneBiomeResultAt(seed, x, z).getBiome();
        b.append("biome=").append(bi == null ? "?" : bi.getName());
        if (bi instanceof CustomBiome) b.append(";custom");
        return b.toString();
    }

    public int seed() {
        return seed;
    }

    /** The whole name, from its file: the supplier's own is only the part a pattern's star stood for. */
    private String name(WorldGenPrefabSupplier s) {
        return names.computeIfAbsent(s.getPath().toString(), k -> {
            String n = k.replace('\\', '/');
            int i = n.indexOf("Server/Prefabs/");
            return (i < 0 ? n : n.substring(i + 15)).replace(".prefab.json", "").replace(".lpf", "");
        });
    }

    @Override
    public PrefabLoadingCache getPrefabLoadingCache() {
        return cache;
    }

    /** Every prefab with any part in a chunk, each after its parent. On the generator's own threads. */
    @SuppressWarnings("removal")
    public CompletableFuture<List<Placement>> ask(int cx, int cz) {
        if (isChunkOutsideGeneratableArea(cx, cz)) return CompletableFuture.completedFuture(Collections.emptyList());
        return run(() -> {
            List<Placement> out = new ArrayList<>();
            asked.set(new Asked(out, new ArrayDeque<>()));
            try {
                GeneratedChunk c = new GeneratedChunk();
                c.getBlockChunk().setCoordinates(ChunkUtil.indexChunk(cx, cz), cx, cz);
                ChunkGeneratorExecution e = new ChunkGeneratorExecution(seed, this, c);
                CavePopulator.populate(seed, e);
                inCave.remove();
                PrefabPopulator.populate(seed, e);
            } finally {
                asked.remove();
                inCave.remove();
            }
            return out;
        });
    }

    /** The column new players start at, or null. */
    @SuppressWarnings("removal")
    public CompletableFuture<int[]> spawn() {
        return run(() -> {
            for (UniquePrefabEntry u : getUniquePrefabs(seed)) if (u.isSpawnLocation()) return new int[] {u.getPosition().x, u.getPosition().z};
            return null;
        });
    }

    /** The generator's ground height at a column. Not under any lock. */
    public int ground(int x, int z) {
        return getHeight(seed, x, z);
    }

    /**
     * {@code [x, z, dy]} in the prefab's own frame for each column the game moved (its rule, {@code PrefabPasteUtil}: the
     * ground's height less the height at the origin; the origin's height is set only for fitted prefabs, PRO-017).
     */
    public List<int[]> columnShifts(Placement p) {
        List<int[]> out = new ArrayList<>();
        if (!p.fitted) return out;
        int back = (360 - p.yaw) % 360;
        for (int x = p.bounds.minX; x <= p.bounds.maxX; x++) for (int z = p.bounds.minZ; z <= p.bounds.maxZ; z++) {
            int dy = ground(x, z) - p.originHeight;
            if (dy == 0) continue;
            int[] f = Placement.turn(back, x - p.origin.x, z - p.origin.z);
            out.add(new int[] {f[0], f[1], dy});
        }
        return out;
    }

    /** The top lies below the generator's ground at the footprint's centre and corners (the lowest of the five). */
    public boolean underground(Placement p) {
        Box b = p.bounds;
        int low = Math.min(ground((b.minX + b.maxX) / 2, (b.minZ + b.maxZ) / 2),
            Math.min(Math.min(ground(b.minX, b.minZ), ground(b.maxX, b.minZ)), Math.min(ground(b.minX, b.maxZ), ground(b.maxX, b.maxZ))));
        return b.maxY < low;
    }

    /**
     * The share of the prefab's own blocks still in place at its known position, each fitted column moved as the game moved
     * it; null when its buffer isn't known or some of its ground isn't in memory. On the world's thread. Air in the prefab
     * isn't counted.
     */
    public Double integrity(World w, Placement p) {
        IPrefabBuffer real = buffers.get(p.prefab);
        if (real == null) return null;
        ChunkStore cs = w.getChunkStore();
        int[] seen = new int[2];
        boolean[] missing = new boolean[1];
        Map<Long, BlockSection> sections = new java.util.HashMap<>();
        Map<Long, Integer> shift = new java.util.HashMap<>();
        PrefabBufferCall call = new PrefabBufferCall(new Random(0), PrefabRotation.values()[(p.yaw / 90) & 3]);
        real.forEach(IPrefabBuffer.iterateAllColumns(), (x, y, z, id, holder, a, b, c, t, d, e) -> {
            if (id == 0 || missing[0]) return;
            int wx = p.origin.x + x, wz = p.origin.z + z;
            int dy = p.fitted ? shift.computeIfAbsent(((long) wx << 32) ^ (wz & 0xffffffffL), k -> ground(wx, wz) - p.originHeight) : 0;
            int wy = p.origin.y + y + dy;
            int sy = wy >> 5;
            if (sy < 0 || sy >= HytaleChunks.SECTIONS) return;
            int cx = wx >> 5, cz = wz >> 5;
            long key = ((long) cx & 0x1fffff) << 42 | ((long) cz & 0x1fffff) << 21 | (sy & 0x1fffff);
            BlockSection s = sections.computeIfAbsent(key, k -> {
                Ref<ChunkStore> ref = cs.getChunkSectionReference(cx, sy, cz);
                return ref == null || !ref.isValid() ? null : cs.getStore().getComponent(ref, BlockSection.getComponentType());
            });
            if (s == null) {
                missing[0] = true;
                return;
            }
            seen[1]++;
            if (s.get(ChunkUtil.indexBlock(wx & 31, wy & 31, wz & 31)) == id) seen[0]++;
        }, (x, z, holders, t) -> {}, (x, y, z, path, a, b, c, weights, rot, t) -> {}, call);
        if (missing[0] || seen[1] == 0) return null;
        return seen[0] / (double) seen[1];
    }

    /** A prefab as the generator reads it, that says when it's pasted. Everything else goes to the real one. */
    private final class Buffer implements IPrefabBuffer {
        private final String name;
        private final IPrefabBuffer real;

        Buffer(String name, IPrefabBuffer real) {
            this.name = name;
            this.real = real;
        }

        @Override
        public <T extends PrefabBufferCall> void forEach(ColumnPredicate<T> columns, BlockConsumer<T> blocks, EntityConsumer<T> entities, ChildConsumer<T> children, T t) {
            Asked q = asked.get();
            if (q == null || !(t instanceof PrefabPasteUtil.PrefabPasteBuffer p)) {
                real.forEach(columns, blocks, entities, children, t);
                return;
            }
            int x = p.posWorld.x, y = p.posWorld.y, z = p.posWorld.z;
            PrefabRotation r = p.rotation;
            Placement me = new Placement(name, new Pos(x, y, z), r.ordinal() * 90,
                new Box(x + real.getMinX(r), y + real.getMinY(), z + real.getMinZ(r), x + real.getMaxX(r), y + real.getMaxY(), z + real.getMaxZ(r)),
                p.fitHeightmap, p.fitHeightmap ? p.originHeight : 0, q.within.peek());
            q.found.add(me);
            Map<String, String> f = facts;
            if (f != null) f.putIfAbsent(me.key(), fact(x, y, z));
            q.within.push(me);
            try {
                real.forEach(columns, blocks, entities, children, t);
            } finally {
                q.within.pop();
            }
        }

        @Override public int getAnchorX() { return real.getAnchorX(); }
        @Override public int getAnchorY() { return real.getAnchorY(); }
        @Override public int getAnchorZ() { return real.getAnchorZ(); }
        @Override public int getMinX(PrefabRotation r) { return real.getMinX(r); }
        @Override public int getMinY() { return real.getMinY(); }
        @Override public int getMinZ(PrefabRotation r) { return real.getMinZ(r); }
        @Override public int getMaxX(PrefabRotation r) { return real.getMaxX(r); }
        @Override public int getMaxY() { return real.getMaxY(); }
        @Override public int getMaxZ(PrefabRotation r) { return real.getMaxZ(r); }
        @Override public int getMinYAt(PrefabRotation r, int x, int z) { return real.getMinYAt(r, x, z); }
        @Override public int getMaxYAt(PrefabRotation r, int x, int z) { return real.getMaxYAt(r, x, z); }
        @Override public int getColumnCount() { return real.getColumnCount(); }
        @Override public PrefabBuffer.ChildPrefab[] getChildPrefabs() { return real.getChildPrefabs(); }
        @Override public <T> void forEachEntity(EntityConsumer<T> e, T t) { real.forEachEntity(e, t); }
        @Override public <T> void forEachRaw(ColumnPredicate<T> c, RawBlockConsumer<T> b, FluidConsumer<T> f, EntityConsumer<T> e, T t) { real.forEachRaw(c, b, f, e, t); }
        @Override public <T> boolean forEachRaw(ColumnPredicate<T> c, RawBlockPredicate<T> b, FluidPredicate<T> f, EntityPredicate<T> e, T t) { return real.forEachRaw(c, b, f, e, t); }
        @Override public int getBlockId(int x, int y, int z) { return real.getBlockId(x, y, z); }
        @Override public int getFiller(int x, int y, int z) { return real.getFiller(x, y, z); }
        @Override public int getRotationIndex(int x, int y, int z) { return real.getRotationIndex(x, y, z); }
    }
}
