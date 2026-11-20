package halsmapper.core.survey;

import halsmapper.core.dnc.GeneratorSource;
import halsmapper.core.geom.Pos;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.network.SurveyRecord;
import halsmapper.core.world.ChunkSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One world's survey (V1.1 §2.9): which chunk to work on next, and the shared pieces the jobs use. The work
 * itself is done by {@link SurveyJob}s (background and cold) and {@link AreaJob}s; this class only decides and
 * remembers.
 *
 * <p>Order of work (§2.9.3): chunks marked dirty near players; rings around each online player out to
 * {@link Settings#playerRadius}; rings around the anchors (spawn first, then markers and quest starts) out to
 * {@link Settings#anchorRadius}; then outward from spawn up to {@link Settings#capRadius}.
 */
public final class Survey {
    public static final class Settings {
        public int playerRadius = 8;
        public int anchorRadius = 8;
        public int capRadius = 64;
        /** Generator copies in flight at once. */
        public int maxGenerating = 4;
        /** Generated columns kept between chunks (neighbours share halos); about 2 MB each. */
        public int generatedCache = 16;
        /** Copied sections kept between chunks (neighbours share halos). */
        public int sectionCache = 160;
        /** Survey chunks nobody has loaded from generator copies (§2.9.4). */
        public boolean generatorCopies = true;
        /** Chunks the outward walk looks at per call of {@link #next()}. */
        public int lookPerCall = 256;
    }

    /** What a chunk needs. */
    public enum Need {
        NONE, SURVEY, VERIFY,
        /** Unknown until the chunk's region is read (it's been asked for). */
        LOAD
    }

    public final String world;
    public final ChunkSource live;
    public final GeneratorSource generator;
    public final NetworkParams params;
    public final SurveyStore store;
    public final Settings settings;
    /**
     * The generator's zones and biomes for the records' Surface part (V1.2 §1.7), asked on the world's thread
     * while a chunk is copied and analysed; null keeps the zone the terrain's environment gives, and no biome.
     */
    public halsmapper.core.network.SurfaceZones zones;
    private final List<int[]> players = new ArrayList<>();
    private final List<int[]> anchors = new ArrayList<>();

    // Outward cursor (stage 4): ring and index around spawn.
    private int ring;
    private int ringIndex;
    private boolean outwardDone;

    /** Copied sections, shared by consecutive chunks' halos; most recently used last. */
    private final LinkedHashMap<Long, Snapshot.Compact> cache = new LinkedHashMap<>();
    private final LinkedHashMap<Long, Boolean> cacheMarks = new LinkedHashMap<>();

    public Survey(String world, ChunkSource live, GeneratorSource generator, NetworkParams params, SurveyStore store, Settings settings) {
        this.world = world;
        this.live = live;
        this.generator = generator;
        this.params = params;
        this.store = store;
        this.settings = settings == null ? new Settings() : settings;
    }

    public int size() {
        return live.sectionSize();
    }

    /** Online players' positions (block coordinates). */
    public void setPlayers(List<Pos> ps) {
        players.clear();
        for (Pos p : ps) players.add(new int[] {Math.floorDiv(p.x, size()), Math.floorDiv(p.z, size())});
    }

    /** Spawn first, then markers' and quests' positions. The outward stage starts from the first. */
    public void setAnchors(List<Pos> ps) {
        int[] oldSpawn = anchors.isEmpty() ? null : anchors.get(0);
        anchors.clear();
        for (Pos p : ps) anchors.add(new int[] {Math.floorDiv(p.x, size()), Math.floorDiv(p.z, size())});
        int[] spawn = anchors.isEmpty() ? null : anchors.get(0);
        if (spawn == null || oldSpawn == null || spawn[0] != oldSpawn[0] || spawn[1] != oldSpawn[1]) restartOutward();
    }

    private void restartOutward() {
        ring = 0;
        ringIndex = 0;
        outwardDone = false;
    }

    /**
     * A block changed at (x, z): every chunk whose halo reaches it (the chunk and, within the cap of a face, its
     * neighbours) is dirty, and its copied sections are dropped (V1.1 §2.9.2, "After a change").
     */
    public void changed(int x, int z) {
        int s = size(), h = params.halo;
        int cx0 = Math.floorDiv(x - h, s), cx1 = Math.floorDiv(x + h, s);
        int cz0 = Math.floorDiv(z - h, s), cz1 = Math.floorDiv(z + h, s);
        for (int cz = cz0; cz <= cz1; cz++)
            for (int cx = cx0; cx <= cx1; cx++) {
                if (store.has(cx, cz)) store.markDirty(cx, cz);
            }
        forgetColumn(Math.floorDiv(x, s), Math.floorDiv(z, s));
        restartOutward();
    }

    /** A whole chunk changed (loaded with a different content, or reset). */
    public void chunkChanged(int cx, int cz) {
        int c = size() / 2;
        changed(cx * size() + c, cz * size() + c);
        changed(cx * size(), cz * size());
        changed(cx * size() + size() - 1, cz * size() + size() - 1);
        changed(cx * size(), cz * size() + size() - 1);
        changed(cx * size() + size() - 1, cz * size());
    }

    /** Can this chunk's blocks be had now: loaded, or from the generator? */
    public boolean available(int cx, int cz) {
        return live.isLoaded(cx, cz) || (generator != null && settings.generatorCopies);
    }

    /**
     * What the chunk needs. From its record when its region is in memory, else from the region file's index
     * ({@link SurveyStore#known}), so choosing work reads no region. {@link Need#LOAD} (the region is asked for)
     * when the answer needs the region: its file has no index, or the record is to be verified (its hashes).
     */
    public Need need(int cx, int cz) {
        boolean exists, complete;
        SurveyRecord.Source source;
        int unknown;
        SurveyRecord r = store.peek(cx, cz);
        if (r != null || store.ready(cx, cz)) {
            exists = r != null;
            // A record from an older file has no Surface part: it still serves caves, and is surveyed again for it.
            complete = exists && r.analyzer == SurveyRecord.ANALYZER_VERSION && r.surface != null;
            source = exists ? r.source : null;
            unknown = exists ? r.unknownNeighbours : 0;
        } else if (!store.indexed(cx, cz)) {
            store.want(cx, cz);
            return Need.LOAD;
        } else {
            halsmapper.core.network.SurveyCodec.Entry e = store.known(cx, cz);
            exists = e != null;
            complete = exists && e.analyzer == SurveyRecord.ANALYZER_VERSION && e.surface;
            source = exists ? e.source : null;
            unknown = exists ? e.unknownNeighbours : 0;
        }
        if (!complete || store.isDirty(cx, cz)) {
            return available(cx, cz) ? Need.SURVEY : Need.NONE;
        }
        boolean loaded = live.isLoaded(cx, cz);
        if (source == SurveyRecord.Source.GENERATED_UNVERIFIED && loaded) {
            if (r == null) {
                store.want(cx, cz);
                return Need.LOAD;
            }
            return Need.VERIFY;
        }
        if (unknown != 0) {
            for (int k = 0; k < SurveyRecord.NEIGHBOURS.length; k++) {
                if ((unknown & (1 << k)) == 0) continue;
                int[] d = SurveyRecord.NEIGHBOURS[k];
                // Only a neighbour that's loaded now: one the generator couldn't give last time won't be given now.
                if (live.isLoaded(cx + d[0], cz + d[1])) {
                    return available(cx, cz) ? Need.SURVEY : Need.NONE;
                }
            }
        }
        return Need.NONE;
    }

    /** The next chunk to work on, as {cx, cz}, or null when the survey has caught up. */
    public int[] next() {
        // A region asked for (by the walk, a reader, or a record waiting to be written over it) is read first, by
        // the background job: say there's work.
        if (store.nextWanted() != null && store.roomToLoad()) return NOT_YET;
        // 1. Dirty near players; 2. rings around players.
        for (int[] p : players) {
            int[] c = firstInRings(p[0], p[1], settings.playerRadius, true);
            if (c != null) return c;
        }
        for (int[] p : players) {
            int[] c = firstInRings(p[0], p[1], settings.playerRadius, false);
            if (c != null) return c;
        }
        // 3. Rings around spawn, markers and quest starts.
        for (int[] a : anchors) {
            int[] c = firstInRings(a[0], a[1], settings.anchorRadius, false);
            if (c != null) return c;
        }
        // 4. Outward from spawn, up to the cap: a bounded look per call (the whole cap is thousands of chunks, and a
        // block change restarts the walk), so one call never holds the world thread long.
        if (anchors.isEmpty() || outwardDone) return null;
        int[] spawn = anchors.get(0);
        int budget = settings.lookPerCall;
        while (ring <= settings.capRadius) {
            List<int[]> cells = Rings.ring(spawn[0], spawn[1], ring);
            while (ringIndex < cells.size()) {
                if (budget-- <= 0) return NOT_YET;
                int[] c = cells.get(ringIndex);
                Need n = need(c[0], c[1]);
                if (n == Need.LOAD) return NOT_YET;
                if (n != Need.NONE) return c;
                ringIndex++;
            }
            ring++;
            ringIndex = 0;
        }
        outwardDone = true;
        return null;
    }

    /** From {@link #next()}: nothing found within this call's look; ask again on a later step. */
    public static final int[] NOT_YET = new int[0];

    private int[] firstInRings(int cx, int cz, int radius, boolean dirtyOnly) {
        for (int r = 0; r <= radius; r++) {
            for (int[] c : Rings.ring(cx, cz, r)) {
                if (dirtyOnly && !store.isDirty(c[0], c[1])) continue;
                Need n = need(c[0], c[1]);
                if (n == Need.LOAD) return NOT_YET;
                if (n != Need.NONE) return c;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------------------------------------------
    // Section cache (game thread only)
    // ---------------------------------------------------------------------------------------------------

    Snapshot.Compact cached(int cx, int sy, int cz) {
        long k = Snapshot.secKey(cx, sy, cz);
        Snapshot.Compact c = cache.get(k);
        if (c != null || cache.containsKey(k)) {
            cache.remove(k);
            cache.put(k, c);
        }
        return c;
    }

    boolean isCached(int cx, int sy, int cz) {
        return cache.containsKey(Snapshot.secKey(cx, sy, cz));
    }

    void cache(int cx, int sy, int cz, Snapshot.Compact c) {
        long k = Snapshot.secKey(cx, sy, cz);
        cache.remove(k);
        cache.put(k, c);
        while (cache.size() > settings.sectionCache) {
            long eldest = cache.keySet().iterator().next();
            cache.remove(eldest);
        }
    }

    /** Whether the cached column came from the generator (its record would be unverified). */
    void markGenerated(int cx, int cz, boolean generated) {
        long k = Snapshot.colKey(cx, cz);
        cacheMarks.remove(k);
        cacheMarks.put(k, generated);
        while (cacheMarks.size() > settings.sectionCache) {
            long eldest = cacheMarks.keySet().iterator().next();
            cacheMarks.remove(eldest);
        }
    }

    /** Generated columns' non-air sections, by column; most recently used last. */
    private final LinkedHashMap<Long, List<halsmapper.core.world.SectionData>> generated = new LinkedHashMap<>();

    List<halsmapper.core.world.SectionData> generatedColumn(int cx, int cz) {
        long k = Snapshot.colKey(cx, cz);
        List<halsmapper.core.world.SectionData> c = generated.remove(k);
        if (c != null) generated.put(k, c);
        return c;
    }

    void cacheGenerated(int cx, int cz, List<halsmapper.core.world.SectionData> sections) {
        long k = Snapshot.colKey(cx, cz);
        generated.remove(k);
        generated.put(k, sections);
        while (generated.size() > settings.generatedCache) {
            long eldest = generated.keySet().iterator().next();
            generated.remove(eldest);
        }
    }

    void forgetColumn(int cx, int cz) {
        generated.remove(Snapshot.colKey(cx, cz));
        for (int sy = live.minSection(); sy <= live.maxSection(); sy++) cache.remove(Snapshot.secKey(cx, sy, cz));
        cacheMarks.remove(Snapshot.colKey(cx, cz));
    }

    /** Where the survey stands, for status lines. */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("records", (long) store.count());
        m.put("recordsInMemory", (long) store.loadedCount());
        m.put("regionsInMemory", (long) store.loadedRegions());
        m.put("memoryKB", store.bytes() / 1024);
        m.put("outwardRing", (long) ring);
        m.put("caughtUp", outwardDone);
        return m;
    }
}
