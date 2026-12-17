package halsmapper.hytale;

import com.hypixel.hytale.server.core.universe.world.World;
import halsmapper.core.inventory.ChunkRecord;
import halsmapper.core.inventory.Inventory;
import halsmapper.core.inventory.SpawnerRecord;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.survey.Survey;
import halsmapper.core.survey.SurveyStore;
import halsmapper.hytale.world.HytaleChunks;
import halsmapper.hytale.world.HytaleEntities;
import halsmapper.hytale.world.HytaleGenerator;
import halsmapper.hytale.world.HytaleSurface;
import halsmapper.hytale.world.HytaleZones;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Hal's Mapper's state for one world: its chunk source, inventory, generator and entity ports. */
public final class WorldState {
    public final String name;
    public final World world;
    public final HytaleChunks chunks;
    public final Inventory inventory;
    public final HytaleGenerator generator;
    public final HytaleEntities entities;
    /** Loads the rest of each column a player's view reaches (Hytale 0.8.1 loads a sphere; CD-271). */
    public final halsmapper.hytale.world.WholeColumns columns;
    /** Chunks whose prefab hits are known (matched since the last change); the hits live in the inventory. */
    private final Set<Long> prefabsMatched = new HashSet<>();
    /** The node map, surveyed in the background (V1.1 §2.9). */
    public final SurveyStore surveyStore = new SurveyStore();
    public final Survey survey;
    /** A background survey job is submitted and not finished yet. */
    volatile boolean surveyRunning;

    WorldState(World world, HytaleChunks chunks, long cacheBytes, NetworkParams params, Settings settings) {
        this.name = world.getName();
        this.world = world;
        this.chunks = chunks;
        this.inventory = new Inventory(name, chunks.sectionSize(), chunks.minSection(), chunks.maxSection(), cacheBytes);
        this.inventory.setBuild(chunks.build());
        this.generator = new HytaleGenerator(world);
        this.entities = new HytaleEntities(world);
        this.columns = new halsmapper.hytale.world.WholeColumns(world);
        Survey.Settings ss = new Survey.Settings();
        ss.playerRadius = settings.surveyPlayerRadius;
        ss.anchorRadius = settings.surveyAnchorRadius;
        ss.capRadius = settings.surveyCapRadius;
        ss.generatorCopies = settings.surveyGeneratorCopies;
        this.survey = new Survey(name, chunks, generator, params, surveyStore, ss);
        HytaleZones zones = new HytaleZones(world);
        if (zones.available()) survey.zones = zones;
    }

    /**
     * The surface overland legs read (V1.2 §1.7): the survey's records where the chunk is surveyed (no world
     * reads, ready at once), else the world's heightmaps and the generator's zones ({@link HytaleSurface}). Use on
     * this world's thread (the records change there).
     */
    public halsmapper.core.directions.SurfaceSource surface() {
        return new halsmapper.core.survey.SurveySurface(surveyStore, chunks.sectionSize(),
            new HytaleSurface(world, new halsmapper.core.world.WorldView(chunks)));
    }

    /** A block changed: the section is rescanned when next asked, the chunk's prefab hits are re-matched, and the
     * survey records whose halo reaches it are redone. */
    public void changed(int x, int y, int z) {
        int size = chunks.sectionSize();
        sectionChanged(Math.floorDiv(x, size), Math.floorDiv(y, size), Math.floorDiv(z, size));
        survey.changed(x, z);
    }

    private void sectionChanged(int cx, int sy, int cz) {
        inventory.markSectionDirty(cx, sy, cz);
        prefabsMatched.remove(Inventory.chunkKey(cx, cz));
    }

    /**
     * Revalidates by change counter (HM-005 P6: another plugin's block writes fire no events): every section read
     * in the chunk range whose counter moved is marked dirty. On the world's thread, under the lock. Returns how many.
     */
    public int revalidate(int cx0, int cz0, int cx1, int cz1) {
        int n = 0;
        for (long k : chunks.readSections()) {
            int cx = HytaleChunks.keyX(k), sy = HytaleChunks.keyY(k), cz = HytaleChunks.keyZ(k);
            if (cx < cx0 || cx > cx1 || cz < cz0 || cz > cz1) continue;
            if (chunks.changedSince(cx, sy, cz)) {
                sectionChanged(cx, sy, cz);
                if (surveyStore.has(cx, cz)) survey.chunkChanged(cx, cz);
                n++;
            }
        }
        return n;
    }

    /**
     * Refreshes the spawner records of the loaded chunks in range from the world's live spawn markers (P5). On the
     * world's thread, under the lock.
     */
    public void refreshSpawners(int cx0, int cz0, int cx1, int cz1) {
        int size = chunks.sectionSize();
        Map<Long, List<SpawnerRecord>> byChunk = new TreeMap<>();
        for (SpawnerRecord r : entities.spawnMarkers()) {
            int cx = Math.floorDiv(r.pos.x, size), cz = Math.floorDiv(r.pos.z, size);
            if (cx < cx0 || cx > cx1 || cz < cz0 || cz > cz1) continue;
            byChunk.computeIfAbsent(Inventory.chunkKey(cx, cz), k -> new ArrayList<>()).add(r);
        }
        for (int cz = cz0; cz <= cz1; cz++) {
            for (int cx = cx0; cx <= cx1; cx++) {
                if (!chunks.isLoaded(cx, cz)) continue;
                List<SpawnerRecord> list = byChunk.get(Inventory.chunkKey(cx, cz));
                inventory.setSpawners(cx, cz, list == null ? new ArrayList<>() : list);
            }
        }
    }

    /** The generator reader's placements as hits (V1.1 §2.9.11 e); set by the mapper. Null answers fall back to matching. */
    volatile java.util.function.BiFunction<Integer, Integer, List<PrefabHit>> placed;

    /**
     * The chunk's prefab hits, or null when they aren't known. Where the generator reader has asked the chunk, its
     * placements; else what block matching found.
     */
    public List<PrefabHit> prefabHits(int cx, int cz) {
        java.util.function.BiFunction<Integer, Integer, List<PrefabHit>> f = placed;
        if (f != null) {
            List<PrefabHit> p = f.apply(cx, cz);
            if (p != null) return p;
        }
        if (!prefabsMatched.contains(Inventory.chunkKey(cx, cz))) return null;
        boolean stale = false;
        for (int sy = chunks.minSection(); sy <= chunks.maxSection() && !stale; sy++) stale = chunks.changedSince(cx, sy, cz);
        if (stale) {
            prefabsMatched.remove(Inventory.chunkKey(cx, cz));
            return null;
        }
        ChunkRecord r = inventory.record(cx, cz);
        return r == null ? null : r.prefabHits;
    }

    public void storePrefabHits(int cx, int cz, List<PrefabHit> hits) {
        inventory.setPrefabHits(cx, cz, hits);
        prefabsMatched.add(Inventory.chunkKey(cx, cz));
    }
}
