package halsmapper.core.inventory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * One world's chunk inventory cache (design V1.0 §2.4): an LRU map of chunk records capped by estimated
 * memory, dirty marking from change events, re-hash revalidation after {@link #RECHECK_MILLIS}, and a full
 * invalidation when the server build changes. Records are grouped into 16x16-chunk regions for the
 * {@code .hmi} files, written through a {@link Store}.
 */
public final class Inventory {
    public static final long DEFAULT_CAP_BYTES = 64L * 1024 * 1024;
    public static final long RECHECK_MILLIS = 10L * 60 * 1000;
    public static final int REGION_CHUNKS = 16;

    public enum Validity {
        /** Not in the cache. */
        MISSING,
        /** A change event touched it. */
        DIRTY,
        /** Older than {@link #RECHECK_MILLIS}: re-hash before trusting it. */
        NEEDS_RECHECK,
        VALID
    }

    public final String world;
    public final int size;
    public final int minSection;
    public final int maxSection;
    private long capBytes;
    private String build;
    private final LinkedHashMap<Long, ChunkRecord> records = new LinkedHashMap<>(64, 0.75f, true);
    /** Regions with changes not yet written (region key). */
    private final TreeSet<Long> changedRegions = new TreeSet<>();
    private long bytes;

    public Inventory(String world, int sectionSize, int minSection, int maxSection, long capBytes) {
        this.world = world;
        this.size = sectionSize;
        this.minSection = minSection;
        this.maxSection = maxSection;
        this.capBytes = capBytes;
    }

    public static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    public static long regionKey(int rx, int rz) {
        return chunkKey(rx, rz);
    }

    public static int regionOf(int c) {
        return Math.floorDiv(c, REGION_CHUNKS);
    }

    public void setCapBytes(long capBytes) {
        this.capBytes = capBytes;
        evict();
    }

    public String build() {
        return build;
    }

    /**
     * Sets the server build. A different build than the cache was made with drops everything (block keys and
     * generation may have moved). Returns true when that happened.
     */
    public boolean setBuild(String build) {
        boolean changed = this.build != null && !this.build.equals(build);
        this.build = build;
        if (changed) {
            records.clear();
            changedRegions.clear();
            bytes = 0;
        }
        return changed;
    }

    /** Looks a record up and marks it recently used. Null when absent. */
    public ChunkRecord record(int cx, int cz) {
        return records.get(chunkKey(cx, cz));
    }

    public ChunkRecord recordOrCreate(int cx, int cz) {
        long k = chunkKey(cx, cz);
        ChunkRecord r = records.get(k);
        if (r == null) {
            r = new ChunkRecord(cx, cz, size, minSection, maxSection);
            records.put(k, r);
            bytes += r.estimatedBytes();
        }
        return r;
    }

    public SectionSummary summary(int cx, int sy, int cz) {
        ChunkRecord r = records.get(chunkKey(cx, cz));
        return r == null ? null : r.section(sy);
    }

    public Validity validity(int cx, int sy, int cz, long nowMillis) {
        SectionSummary s = summary(cx, sy, cz);
        if (s == null) return Validity.MISSING;
        if (s.dirty) return Validity.DIRTY;
        if (build != null && s.build != null && !build.equals(s.build)) return Validity.DIRTY;
        if (nowMillis - s.checkedMillis > RECHECK_MILLIS) return Validity.NEEDS_RECHECK;
        return Validity.VALID;
    }

    /** Stores a fresh summary (replacing any older one) and marks its region changed. */
    public void put(SectionSummary s, long nowMillis) {
        ChunkRecord r = recordOrCreate(s.cx, s.cz);
        bytes -= r.estimatedBytes();
        s.checkedMillis = nowMillis;
        s.dirty = false;
        r.sections.put(s.sy, s);
        bytes += r.estimatedBytes();
        changedRegions.add(regionKey(regionOf(s.cx), regionOf(s.cz)));
        evict();
    }

    /** The summary was re-hashed and still matches. */
    public void markChecked(int cx, int sy, int cz, long nowMillis) {
        SectionSummary s = summary(cx, sy, cz);
        if (s != null) s.checkedMillis = nowMillis;
    }

    /** A block changed at a world position (place, break, environment break): its section goes dirty. */
    public void markDirty(int x, int y, int z) {
        markSectionDirty(Math.floorDiv(x, size), Math.floorDiv(y, size), Math.floorDiv(z, size));
    }

    public void markSectionDirty(int cx, int sy, int cz) {
        SectionSummary s = summary(cx, sy, cz);
        if (s != null) s.dirty = true;
    }

    /** Replaces a chunk's spawners (refreshed with its scan). */
    public void setSpawners(int cx, int cz, List<SpawnerRecord> spawners) {
        ChunkRecord r = recordOrCreate(cx, cz);
        r.spawners.clear();
        r.spawners.addAll(spawners);
        changedRegions.add(regionKey(regionOf(cx), regionOf(cz)));
    }

    /** Replaces a chunk's prefab hits. */
    public void setPrefabHits(int cx, int cz, List<halsmapper.core.prefab.PrefabHit> hits) {
        ChunkRecord r = recordOrCreate(cx, cz);
        r.prefabHits.clear();
        r.prefabHits.addAll(hits);
        changedRegions.add(regionKey(regionOf(cx), regionOf(cz)));
    }

    /** Exposed blocks by key over the chunks within {@code radius} chunks of a block position: what's common there. */
    public Map<String, Integer> exposedAround(int x, int z, int radius) {
        int cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size);
        Map<String, Integer> out = new LinkedHashMap<>();
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                ChunkRecord r = record(cx + dx, cz + dz);
                if (r == null) continue;
                for (SectionSummary s : r.sections.values()) {
                    for (Map.Entry<String, Integer> e : s.exposed.entrySet()) out.merge(e.getKey(), e.getValue(), Integer::sum);
                }
            }
        }
        return out;
    }

    public long estimatedBytes() {
        return bytes;
    }

    public int recordCount() {
        return records.size();
    }

    /** Records in a region, sorted by (cx, cz). */
    public List<ChunkRecord> recordsInRegion(int rx, int rz) {
        List<ChunkRecord> out = new ArrayList<>();
        for (ChunkRecord r : records.values()) {
            if (regionOf(r.cx) == rx && regionOf(r.cz) == rz) out.add(r);
        }
        out.sort((a, b) -> a.cx != b.cx ? Integer.compare(a.cx, b.cx) : Integer.compare(a.cz, b.cz));
        return out;
    }

    /** Regions with unwritten changes, as {rx, rz}, in a fixed order. */
    public List<int[]> changedRegions() {
        List<int[]> out = new ArrayList<>();
        for (long k : changedRegions) out.add(new int[] {(int) (k >> 32), (int) k});
        out.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        return out;
    }

    /** One changed region's records, copied for encoding later, away from the caller's lock. */
    public static final class Pending {
        public final int rx;
        public final int rz;
        private final List<ChunkRecord> records;

        Pending(int rx, int rz, List<ChunkRecord> records) {
            this.rx = rx;
            this.rz = rz;
            this.records = records;
        }

        /** The region file's bytes. Safe on any thread: it reads only the copies. */
        public byte[] encode() {
            return HmiCodec.encode(records);
        }
    }

    /**
     * Every changed region, copied for a save that encodes and writes later (the periodic save encodes outside
     * the adapter's lock, so no job step waits on it: a 131 ms step at the first save, self-test 2026-11-11). Each
     * record is copied down to its section map and lists; summaries are shared, since they're replaced when a
     * section changes, never edited. Clears the changed set, as {@link #save} does.
     */
    public List<Pending> takeChanged() {
        List<Pending> out = new ArrayList<>();
        for (int[] r : changedRegions()) {
            List<ChunkRecord> copies = new ArrayList<>();
            for (ChunkRecord c : recordsInRegion(r[0], r[1])) {
                ChunkRecord k = new ChunkRecord(c.cx, c.cz, c.size, c.minSection, c.maxSection);
                k.sections.putAll(c.sections);
                k.spawners.addAll(c.spawners);
                k.prefabHits.addAll(c.prefabHits);
                copies.add(k);
            }
            out.add(new Pending(r[0], r[1], copies));
        }
        changedRegions.clear();
        evict();
        return out;
    }

    /** Writes every changed region (on world save). */
    public void save(Store store) {
        for (int[] r : changedRegions()) {
            store.writeRegion(world, r[0], r[1], HmiCodec.encode(recordsInRegion(r[0], r[1])));
        }
        changedRegions.clear();
        evict();
    }

    /**
     * Loads a region file into the cache. Sections already cached are kept (they're newer). Loaded sections
     * count as checked {@code nowMillis - RECHECK_MILLIS - 1}, so the first use re-hashes them. Returns false
     * when there is no file, it can't be read, or it was made by another build.
     */
    public boolean load(Store store, int rx, int rz, long nowMillis) {
        byte[] data = store.readRegion(world, rx, rz);
        if (data == null) return false;
        HmiCodec.Result res = HmiCodec.decode(data);
        if (!res.ok()) return false;
        for (ChunkRecord in : res.records) {
            ChunkRecord r = recordOrCreate(in.cx, in.cz);
            bytes -= r.estimatedBytes();
            for (SectionSummary s : in.sections.values()) {
                if (build != null && s.build != null && !build.equals(s.build)) continue;
                if (!r.sections.containsKey(s.sy)) {
                    s.checkedMillis = nowMillis - RECHECK_MILLIS - 1;
                    r.sections.put(s.sy, s);
                }
            }
            if (r.spawners.isEmpty()) r.spawners.addAll(in.spawners);
            if (r.prefabHits.isEmpty()) r.prefabHits.addAll(in.prefabHits);
            bytes += r.estimatedBytes();
        }
        evict();
        return true;
    }

    /** Drops least-recently-used records over the cap, never ones with unwritten changes. */
    private void evict() {
        if (bytes <= capBytes) return;
        Iterator<Map.Entry<Long, ChunkRecord>> it = records.entrySet().iterator();
        while (bytes > capBytes && it.hasNext()) {
            ChunkRecord r = it.next().getValue();
            if (changedRegions.contains(regionKey(regionOf(r.cx), regionOf(r.cz)))) continue;
            bytes -= r.estimatedBytes();
            it.remove();
        }
    }
}
