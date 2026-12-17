package halsmapper.hytale.world;

import com.hypixel.hytale.builtin.blockspawner.state.BlockSpawner;
import com.hypixel.hytale.component.Holder;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.inventory.container.SimpleItemContainer;
import com.hypixel.hytale.server.core.modules.block.BlockModule;
import com.hypixel.hytale.server.core.modules.block.components.ItemContainerBlock;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.WorldChunk;
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.universe.world.storage.GetChunkFlags;
import com.hypixel.hytale.server.core.universe.world.worldgen.GeneratedBlockChunk;
import com.hypixel.hytale.server.core.universe.world.worldgen.GeneratedChunk;
import com.hypixel.hytale.server.core.universe.world.worldgen.IWorldGen;
import com.hypixel.hytale.server.spawning.spawnmarkers.SpawnMarkerEntity;
import com.hypixel.hytale.builtin.worldgen.chunk.ChunkGenerator;
import com.hypixel.hytale.builtin.worldgen.chunk.ZoneBiomeResult;
import com.hypixel.hytale.builtin.worldgen.container.UniquePrefabContainer;
import halsmapper.core.census.CensusJob;
import halsmapper.core.geom.Pos;
import org.joml.Vector3d;
import org.joml.Vector3i;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The census's chunks (V1.1 §2.9.8). Each is loaded with the ring around it, and the chunk itself kept ticking for a
 * moment, as a player nearby would keep it: chests and spawn markers exist only then (KnowItAll's probes; our P17). What
 * the generator made is asked of the generator: zones, biomes, caves, and which block spawner stood where a chest now is.
 *
 * <p>A chunk nobody has ever generated stays that way unless {@code makeNew}: a census shouldn't grow an operator's world.
 */
public final class HytaleCensus implements CensusJob.Source {
    /** Keeper ticks a chunk must have been awake before it's read. */
    private static final int SETTLE = 30;
    /**
     * A chunk that isn't ready this long after it was asked for counts as absent, and the generator's answer as missing:
     * found 2026-12-04, a census that waited on one chunk for good.
     */
    static final long LIMIT_MS = 120_000;
    /** Where a chunk that ran out of time is reported; set by the caller. */
    public java.util.function.Consumer<String> warn = s -> {};
    private static final long KEEPER_MS = 40;
    /** Zone and biome are asked at this many points a side. */
    private static final int SAMPLES = 4;

    private final World world;
    private final boolean makeNew;
    private final IWorldGen gen;
    private final int seed;
    private final int spawnerId, spawnerLargeId;

    private static final class Want {
        final int cx, cz;
        final List<CompletableFuture<Ref<ChunkStore>>> loads = new ArrayList<>();
        boolean held;
        boolean absent;
        int awake;
        CompletableFuture<Map<String, Object>> made;
        CompletableFuture<Map<Pos, String>> spawners;
        final long since = System.currentTimeMillis();
        /** Said once, when it ran out of time. */
        String late;

        Want(int cx, int cz) {
            this.cx = cx;
            this.cz = cz;
        }

        boolean overdue() {
            return System.currentTimeMillis() - since > LIMIT_MS;
        }
    }

    private final Map<Long, Want> wants = new HashMap<>();
    /** How many wants keep a chunk loaded. */
    private final Map<Long, Integer> holds = new HashMap<>();
    private ScheduledFuture<?> keeper;

    public HytaleCensus(World world, boolean makeNew) {
        this.world = world;
        this.makeNew = makeNew;
        this.gen = world.getChunkStore().getGenerator();
        this.seed = (int) world.getWorldConfig().getSeed();
        this.spawnerId = BlockType.getAssetMap().getIndex("Block_Spawner_Block");
        this.spawnerLargeId = BlockType.getAssetMap().getIndex("Block_Spawner_Block_Large");
    }

    private static long key(int cx, int cz) {
        return ChunkUtil.indexChunk(cx, cz);
    }

    // ---------------------------------------------------------------------------------------------------
    // Getting chunks ready
    // ---------------------------------------------------------------------------------------------------

    @Override
    public CensusJob.State prepare(int cx, int cz) {
        Want w = wants.get(key(cx, cz));
        if (w == null) {
            w = new Want(cx, cz);
            wants.put(key(cx, cz), w);
            int flags = makeNew ? GetChunkFlags.NONE : GetChunkFlags.NO_GENERATE;
            w.loads.add(world.getChunkStore().getChunkReferenceAsync(key(cx, cz), flags));
            if (keeper == null) {
                keeper = GameWork.scheduler().scheduleAtFixedRate(() -> world.execute(this::keepAwake), KEEPER_MS, KEEPER_MS,
                    TimeUnit.MILLISECONDS);
            }
            return CensusJob.State.PENDING;
        }
        if (w.absent) return CensusJob.State.ABSENT;
        if (w.overdue()) {
            String part = w.loads.stream().anyMatch(f -> !f.isDone()) ? "a chunk load (" + w.loads.size() + " asked)" : "waking (" + w.awake + " of " + SETTLE + ")";
            warn.accept("census: chunk " + cx + " " + cz + " wasn't ready after " + LIMIT_MS / 1000 + " s, stuck on " + part + "; counted absent");
            w.absent = true;
            return CensusJob.State.ABSENT;
        }
        for (CompletableFuture<Ref<ChunkStore>> f : w.loads) if (!f.isDone()) return CensusJob.State.PENDING;
        if (w.loads.size() == 1) {
            Ref<ChunkStore> r = w.loads.get(0).isCompletedExceptionally() ? null : w.loads.get(0).join();
            if (r == null || !r.isValid()) {
                w.absent = true;
                return CensusJob.State.ABSENT;
            }
            // Only then the ring: its blocks decide what's exposed at the edges.
            int flags = makeNew ? GetChunkFlags.NONE : GetChunkFlags.NO_GENERATE;
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx != 0 || dz != 0) w.loads.add(world.getChunkStore().getChunkReferenceAsync(key(cx + dx, cz + dz), flags));
                }
            }
            w.made = ask(cx, cz);
            w.spawners = spawners(cx, cz);
            return CensusJob.State.PENDING;
        }
        if (!w.held) {
            w.held = true;
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) hold(cx + dx, cz + dz, 1);
        }
        return w.awake >= SETTLE ? CensusJob.State.READY : CensusJob.State.PENDING;
    }

    private void hold(int cx, int cz, int by) {
        int n = holds.merge(key(cx, cz), by, Integer::sum);
        WorldChunk c = chunk(cx, cz);
        if (c != null && by > 0 && n == 1) c.addKeepLoaded();
        if (n <= 0) {
            holds.remove(key(cx, cz));
            if (c != null) c.removeKeepLoaded();
        }
    }

    private WorldChunk chunk(int cx, int cz) {
        ChunkStore cs = world.getChunkStore();
        Ref<ChunkStore> r = cs.getChunkReference(key(cx, cz));
        return r == null || !r.isValid() ? null : cs.getStore().getComponent(r, WorldChunk.getComponentType());
    }

    /** With no player near, the world puts a chunk back to sleep at once: each one wanted is woken again. */
    private void keepAwake() {
        ChunkStore cs = world.getChunkStore();
        var asleep = ChunkStore.REGISTRY.getNonTickingComponentType();
        for (Want w : wants.values()) {
            if (!w.held) continue;
            Ref<ChunkStore> r = cs.getChunkReference(key(w.cx, w.cz));
            WorldChunk c = chunk(w.cx, w.cz);
            if (c == null) continue;
            c.resetKeepAlive();
            cs.getStore().removeComponentIfExists(r, asleep);
            for (int n = 0; n < HytaleChunks.sectionCount(); n++) {
                Ref<ChunkStore> s = cs.getChunkSectionReference(w.cx, n, w.cz);
                if (s != null && s.isValid()) cs.getStore().removeComponentIfExists(s, asleep);
            }
            w.awake++;
        }
    }

    @Override
    public void release(int cx, int cz) {
        Want w = wants.remove(key(cx, cz));
        if (w == null) return;
        if (w.made != null && !w.made.isDone()) w.made.cancel(false);
        if (w.spawners != null && !w.spawners.isDone()) w.spawners.cancel(false);
        if (w.held) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) hold(cx + dx, cz + dz, -1);
        if (wants.isEmpty() && keeper != null) {
            keeper.cancel(false);
            keeper = null;
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // The generator
    // ---------------------------------------------------------------------------------------------------

    @Override
    public Map<String, Object> generated(int cx, int cz) {
        Want w = wants.get(key(cx, cz));
        if (w == null || w.made == null) return new LinkedHashMap<>();
        if (!w.made.isDone() || !w.spawners.isDone()) {
            if (System.currentTimeMillis() - w.since <= 2 * LIMIT_MS) return null;
            warn.accept("census: the generator didn't answer for chunk " + cx + " " + cz + " in time");
            return why("the generator didn't answer in time");
        }
        try {
            return w.made.join();
        } catch (RuntimeException e) {
            return why("the generator failed: " + e.getMessage());
        }
    }

    private static Map<String, Object> why(String text) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("generatorWhy", text);
        return m;
    }

    @SuppressWarnings("removal") // HM-006: ChunkGenerator.execute is deprecated, but it's the only way in.
    private CompletableFuture<Map<String, Object>> ask(int cx, int cz) {
        if (!(gen instanceof ChunkGenerator)) {
            return CompletableFuture.completedFuture(why("this world's generator can't be asked for zones and caves"));
        }
        try {
            return GameWork.bound((ChunkGenerator) gen, () -> made((ChunkGenerator) gen, seed, cx, cz));
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(why("the generator failed: " + e.getMessage()));
        }
    }

    private static Map<String, Object> made(ChunkGenerator g, int seed, int cx, int cz) {
        Map<String, Object> m = new LinkedHashMap<>();
        int x0 = ChunkUtil.minBlock(cx), z0 = ChunkUtil.minBlock(cz), step = ChunkUtil.SIZE / SAMPLES;
        String[] middle = names(g.getZoneBiomeResultAt(seed, x0 + ChunkUtil.SIZE / 2, z0 + ChunkUtil.SIZE / 2));
        TreeMap<String, Integer> zones = new TreeMap<>(), biomes = new TreeMap<>();
        for (int i = 0; i < SAMPLES; i++) {
            for (int j = 0; j < SAMPLES; j++) {
                String[] n = names(g.getZoneBiomeResultAt(seed, x0 + i * step + step / 2, z0 + j * step + step / 2));
                zones.merge(n[0], 1, Integer::sum);
                biomes.merge(n[1], 1, Integer::sum);
            }
        }
        m.put("zone", middle[0]);
        m.put("biome", middle[1]);
        m.put("zones", longs(zones));
        m.put("biomes", longs(biomes));
        caves(g, seed, cx, cz, m);
        return m;
    }

    private static String[] names(ZoneBiomeResult r) {
        String zone = r == null || r.getZoneResult() == null || r.getZoneResult().getZone() == null ? "unknown" : r.getZoneResult().getZone().name();
        String biome = r == null || r.getBiome() == null ? "unknown" : r.getBiome().getName();
        return new String[] {zone, biome};
    }

    /** The caves that reach into the chunk, by type, and the prefabs the generator placed in them here (probe P13). */
    private static void caves(ChunkGenerator g, int seed, int cx, int cz, Map<String, Object> m) {
        TreeMap<String, Integer> types = new TreeMap<>();
        List<Object> prefabs = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        long idx = ChunkUtil.indexChunk(cx, cz);
        for (var zone : g.getZonePatternProvider().getZones()) {
            if (zone.caveGenerator() == null) continue;
            for (var type : zone.caveGenerator().getCaveTypes()) {
                double reach = type.getMaximumSize();
                List<double[]> entries = new ArrayList<>();
                type.getEntryPointGenerator().collect(seed, ChunkUtil.minBlock(cx) - reach, ChunkUtil.minBlock(cz) - reach,
                    ChunkUtil.maxBlock(cx) + reach, ChunkUtil.maxBlock(cz) + reach, (px, pz) -> entries.add(new double[] {px, pz}));
                for (double[] e : entries) {
                    int x = (int) Math.floor(e[0]), z = (int) Math.floor(e[1]);
                    if (g.getZoneBiomeResultAt(seed, x, z).getZoneResult().getZone() != zone || !type.isEntryThreshold(seed, x, z)) continue;
                    var cave = g.getCave(type, seed, x, z);
                    if (cave == null || !cave.contains(idx) || !seen.add(cave)) continue;
                    types.merge(type.getName(), 1, Integer::sum);
                    var nodes = cave.getCaveNodes(idx);
                    if (nodes == null) continue;
                    for (var node : nodes) {
                        var placed = node.getCavePrefabs();
                        if (placed == null) continue;
                        for (var p : placed) {
                            // A node is listed in every chunk it touches: each prefab counts in the chunk it stands in.
                            if (p.getPrefab() == null || ChunkUtil.chunkCoordinate(p.getX()) != cx || ChunkUtil.chunkCoordinate(p.getZ()) != cz) continue;
                            Map<String, Object> one = new LinkedHashMap<>();
                            one.put("prefab", path(p.getPrefab().getName()));
                            one.put("pos", CensusJob.list(new Pos(p.getX(), p.getY(), p.getZ())));
                            prefabs.add(one);
                        }
                    }
                }
            }
        }
        m.put("caveTypes", longs(types));
        m.put("cavePrefabs", prefabs);
    }

    /** "/Server/Prefabs/Cave/Formations/X.prefab.json" as the matcher names it: "Cave/Formations/X". */
    static String path(String name) {
        String n = name.replace('\\', '/');
        int i = n.indexOf("Prefabs/");
        if (i >= 0) n = n.substring(i + 8);
        return n.endsWith(".prefab.json") ? n.substring(0, n.length() - 12) : n;
    }

    /** Where block spawners stood in the chunk as it was generated, and which: they've since become chests and such. */
    private CompletableFuture<Map<Pos, String>> spawners(int cx, int cz) {
        if (gen == null) return CompletableFuture.completedFuture(new HashMap<>());
        try {
            return GameWork.submit(gen.generate(seed, key(cx, cz), cx, cz)).thenApply(g -> spawners(g, cx, cz)).exceptionally(e -> new HashMap<>());
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(new HashMap<>());
        }
    }

    private Map<Pos, String> spawners(GeneratedChunk g, int cx, int cz) {
        Map<Pos, String> out = new HashMap<>();
        GeneratedBlockChunk b = g == null ? null : g.getBlockChunk();
        if (b == null) return out;
        for (int s = 0; s < HytaleChunks.sectionCount(); s++) {
            var sec = b.getSection(s);
            if (sec == null || sec.isSolidAir()) continue;
            int oy = (s) * ChunkUtil.SIZE;
            for (int y = oy; y < oy + ChunkUtil.SIZE; y++) {
                for (int z = 0; z < ChunkUtil.SIZE; z++) {
                    for (int x = 0; x < ChunkUtil.SIZE; x++) {
                        int id = b.getBlock(x, y, z);
                        if (id != spawnerId && id != spawnerLargeId) continue;
                        Holder<ChunkStore> h = g.getState(x, y, z);
                        BlockSpawner sp = h == null ? null : h.getComponent(BlockSpawner.getComponentType());
                        if (sp != null && sp.getBlockSpawnerId() != null) out.put(new Pos(ChunkUtil.minBlock(cx) + x, y, ChunkUtil.minBlock(cz) + z), sp.getBlockSpawnerId());
                    }
                }
            }
        }
        return out;
    }

    /** The generator's one-of-a-kind prefabs, for the whole world; empty when it can't say. Waits: not on the world's thread. */
    @SuppressWarnings("removal")
    public List<Object> unique() {
        List<Object> out = new ArrayList<>();
        if (!(gen instanceof ChunkGenerator)) return out;
        try {
            UniquePrefabContainer.UniquePrefabEntry[] all = GameWork.bound(((ChunkGenerator) gen), () -> ((ChunkGenerator) gen).getUniquePrefabs(seed)).get(60, TimeUnit.SECONDS);
            for (UniquePrefabContainer.UniquePrefabEntry u : all) {
                if (u == null || u.getPosition() == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", u.getName());
                m.put("pos", CensusJob.list(new Pos(u.getPosition().x, u.getPosition().y, u.getPosition().z)));
                out.add(m);
            }
        } catch (Exception e) {
            // None known: the README says the list may be empty.
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------------------
    // What's alive
    // ---------------------------------------------------------------------------------------------------

    @Override
    public Map<String, Object> live(int cx, int cz, List<Pos> cells) {
        Want w = wants.get(key(cx, cz));
        Map<Pos, String> spawners = w == null || w.spawners == null || !w.spawners.isDone() ? new HashMap<>() : w.spawners.join();
        ChunkStore cs = world.getChunkStore();
        TreeMap<Pos, Map<String, Object>> found = new TreeMap<>();
        cs.getStore().forEachChunk(ItemContainerBlock.getComponentType(), (c, b) -> {
            for (int i = 0; i < c.size(); i++) {
                BlockModule.BlockStateInfo info = c.getComponent(i, BlockModule.BlockStateInfo.getComponentType());
                ItemContainerBlock box = c.getComponent(i, ItemContainerBlock.getComponentType());
                Vector3i at = new Vector3i();
                if (info == null || box == null || !info.fillWorldPos(cs.getStore(), at)) continue;
                if (ChunkUtil.chunkCoordinate(at.x) != cx || ChunkUtil.chunkCoordinate(at.z) != cz) continue;
                Pos p = new Pos(at.x, at.y, at.z);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("block", blockAt(p));
                m.put("pos", CensusJob.list(p));
                if (spawners.containsKey(p)) m.put("spawner", spawners.get(p));
                if (box.getDroplist() != null) m.put("droplist", box.getDroplist());
                m.put("contents", contents(box.getItemContainer()));
                found.put(p, m);
            }
        });
        // Container blocks with no inventory there: either the block has none (a barrel that breaks into its drops), or it
        // has one that isn't awake, which is said.
        TreeMap<String, Integer> without = new TreeMap<>();
        for (Pos p : cells) {
            if (found.containsKey(p) || partOf(found, p)) continue;
            String block = blockAt(p);
            BlockType t = BlockType.fromString(block);
            Holder<ChunkStore> e = t == null ? null : t.getBlockEntity();
            if (e == null || e.getComponent(ItemContainerBlock.getComponentType()) == null) {
                without.merge(block, 1, Integer::sum);
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("block", block);
            m.put("pos", CensusJob.list(p));
            if (spawners.containsKey(p)) m.put("spawner", spawners.get(p));
            m.put("contents", null);
            m.put("why", "its inventory wasn't awake");
            found.put(p, m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("containers", new ArrayList<Object>(found.values()));
        out.put("containersWithoutInventory", longs(without));
        out.put("spawnMarkers", markers(cx, cz));
        return out;
    }

    /** A large chest fills two cells, and its inventory is at one of them. */
    private boolean partOf(TreeMap<Pos, Map<String, Object>> found, Pos p) {
        String block = blockAt(p);
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    Map<String, Object> m = found.get(p.offset(dx, dy, dz));
                    if (m != null && block.equals(m.get("block"))) return true;
                }
            }
        }
        return false;
    }

    private String blockAt(Pos p) {
        ChunkStore cs = world.getChunkStore();
        Ref<ChunkStore> r = cs.getChunkSectionReferenceAtBlock(p.x, p.y, p.z);
        BlockSection sec = r == null || !r.isValid() ? null : cs.getStore().getComponent(r, BlockSection.getComponentType());
        if (sec == null) return "unknown";
        BlockType t = BlockType.getAssetMap().getAsset(sec.get(ChunkUtil.indexBlock(Math.floorMod(p.x, ChunkUtil.SIZE), Math.floorMod(p.y, ChunkUtil.SIZE),
            Math.floorMod(p.z, ChunkUtil.SIZE))));
        return t == null ? "unknown" : t.getId();
    }

    private static List<Object> contents(SimpleItemContainer c) {
        TreeMap<String, Integer> n = new TreeMap<>();
        if (c != null) {
            for (short i = 0; i < c.getCapacity(); i++) {
                ItemStack s = c.getItemStack(i);
                if (s != null && !s.isEmpty()) n.merge(s.getItemId(), s.getQuantity(), Integer::sum);
            }
        }
        List<Object> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : n.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("item", e.getKey());
            m.put("count", (long) e.getValue());
            out.add(m);
        }
        return out;
    }

    private List<Object> markers(int cx, int cz) {
        TreeMap<Pos, String> found = new TreeMap<>();
        world.getEntityStore().getStore().forEachChunk(SpawnMarkerEntity.getComponentType(), (c, b) -> {
            for (int i = 0; i < c.size(); i++) {
                SpawnMarkerEntity e = c.getComponent(i, SpawnMarkerEntity.getComponentType());
                TransformComponent t = c.getComponent(i, TransformComponent.getComponentType());
                if (e == null || t == null || t.getPosition() == null || e.getSpawnMarkerId() == null) continue;
                Vector3d p = t.getPosition();
                if (ChunkUtil.chunkCoordinate(p.x) != cx || ChunkUtil.chunkCoordinate(p.z) != cz) continue;
                found.put(new Pos((int) Math.floor(p.x), (int) Math.floor(p.y), (int) Math.floor(p.z)), e.getSpawnMarkerId());
            }
        });
        List<Object> out = new ArrayList<>();
        for (Map.Entry<Pos, String> e : found.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("marker", e.getValue());
            m.put("pos", CensusJob.list(e.getKey()));
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> longs(Map<String, Integer> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : m.entrySet()) out.put(e.getKey(), (long) e.getValue());
        return out;
    }

    /** The world's seed as its folder has it. */
    public static long seed(World w) {
        return w.getWorldConfig().getSeed();
    }
}
