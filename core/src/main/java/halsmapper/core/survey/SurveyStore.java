package halsmapper.core.survey;

import halsmapper.core.network.Network;
import halsmapper.core.network.SurveyCodec;
import halsmapper.core.network.SurveyRecord;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * One world's build records (V1.1 §2.9.1), the chunks marked dirty, the regions waiting to be written, and the
 * stitched graphs cached per area until a record in the area changes.
 *
 * <p><b>Lazy, capped</b> (2026-11-11: a lived-in world's 4,117 records, read whole at boot, ran a 2 GB server out
 * of memory). Records are kept packed ({@link SurveyRecord#isPacked}, about 30 KB each instead of 1.6 MB). A region
 * file is read only when something needs one of its records: {@link #get} asks for it ({@link #nextWanted}), and a
 * job reads it on a worker ({@link #read}) and hands it back on the world's thread ({@link #install}). Regions are
 * dropped least recently used over {@link #capBytes}, never one with unwritten changes; a dropped region is read
 * again when next needed (V1.1 §2.9.6: "a dropped record just means that chunk is re-surveyed when it next
 * changes"; here it's simply read again).
 *
 * <p>What the background survey needs to choose its next chunk (which chunks have records, their source, surface
 * and unknown neighbours) comes from each schema-3 file's index, read at boot from the files' first bytes
 * ({@link #addRegionFile}), so the survey's walk reads no region. A region whose file has no index (an older
 * schema) is read when the walk reaches it, and written back as schema 3.
 *
 * <p>A record stored into a region whose file isn't read yet waits beside it ({@code pending}); the region is read,
 * the record goes over the file's, and only then is the region written, so a file is never overwritten by part of
 * its region.
 */
public final class SurveyStore {
    public static final int REGION = 16;
    private static final int STITCHED_KEEP = 8;
    /**
     * The most recently used regions are never dropped, whatever the cap: an area job's regions (a search of the
     * default radius spans at most 2 x 2) stay between its load and its stitch.
     */
    static final int KEEP_REGIONS = 4;
    /** {@link #KEEP_REGIONS}, lowered by tests. */
    int keepRegions = KEEP_REGIONS;
    public static final long DEFAULT_CAP_BYTES = 64L * 1024 * 1024;

    /** Port: the world's region files. Called on a worker thread (or the world's, when there are none). */
    public interface Files {
        /** The region file's bytes (decompressed), or null when there's none. */
        byte[] read(int rx, int rz);
    }

    /** A region read on a worker, to {@link #install} on the world's thread. */
    public static final class Loaded {
        final int rx, rz;
        /** Null when the file was missing or unreadable (the region starts empty, and is surveyed again). */
        final List<SurveyRecord> records;
        /** Read from an older schema: written again as the current one. */
        final boolean old;

        Loaded(int rx, int rz, List<SurveyRecord> records, boolean old) {
            this.rx = rx;
            this.rz = rz;
            this.records = records;
            this.old = old;
        }
    }

    private static final class Region {
        final Map<Long, SurveyRecord> records = new HashMap<>();
        long bytes;
    }

    /** Loaded regions, least recently used first. */
    private final LinkedHashMap<Long, Region> loaded = new LinkedHashMap<>(16, 0.75f, true);
    /** Regions with a file (loaded or not). */
    private final Set<Long> onDisk = new HashSet<>();
    /** Regions with a file but no index (older schema): their chunks are unknown until read. */
    private final Set<Long> unindexed = new HashSet<>();
    /** What every known record is, loaded or not (the files' indexes, then the records themselves). */
    private final Map<Long, SurveyCodec.Entry> known = new HashMap<>();
    /** Records stored into regions not read yet, by region. */
    private final Map<Long, Map<Long, SurveyRecord>> pending = new HashMap<>();
    private final TreeSet<Long> wanted = new TreeSet<>();
    private final Set<Long> dirty = new HashSet<>();
    private final TreeSet<Long> changedRegions = new TreeSet<>();
    /** The regions handed to the last save: kept until the next, so they're written before they can be read again. */
    private final Set<Long> saving = new HashSet<>();
    private Files files;
    private long capBytes = DEFAULT_CAP_BYTES;
    private long bytes;
    private long nextVersion;
    private int loads;

    private static final class Stitched {
        final long signature;
        final Network network;
        boolean roomsAdded;

        Stitched(long signature, Network network) {
            this.signature = signature;
            this.network = network;
        }
    }

    /** Most recently used last. */
    private final LinkedHashMap<String, Stitched> stitched = new LinkedHashMap<>();

    static long key(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    private static long regionKey(int rx, int rz) {
        return key(rx, rz);
    }

    private static long regionOf(int cx, int cz) {
        return regionKey(Math.floorDiv(cx, REGION), Math.floorDiv(cz, REGION));
    }

    // ---------------------------------------------------------------------------------------------------
    // Files and the cap
    // ---------------------------------------------------------------------------------------------------

    public void setFiles(Files f) {
        files = f;
    }

    public Files files() {
        return files;
    }

    /** The memory cap for loaded regions (estimated); unchanged regions over it are dropped. */
    public void setCapBytes(long cap) {
        capBytes = Math.max(0, cap);
        evict();
    }

    public long capBytes() {
        return capBytes;
    }

    /** Estimated memory held by loaded regions and pending records. */
    public long bytes() {
        return bytes;
    }

    /** Regions read so far (for tests and status lines). */
    public int loads() {
        return loads;
    }

    /**
     * A region file exists (seen at boot): its index is taken from {@code head}, the file's first bytes
     * (decompressed). Returns how many records the index lists, or -1 when it has none (an older schema: its
     * chunks are known once it's read).
     */
    public int addRegionFile(int rx, int rz, byte[] head) {
        long rk = regionKey(rx, rz);
        onDisk.add(rk);
        List<SurveyCodec.Entry> idx = SurveyCodec.index(head);
        if (idx == null) {
            unindexed.add(rk);
            return -1;
        }
        int n = 0;
        for (SurveyCodec.Entry e : idx) {
            if (e.analyzer != SurveyRecord.ANALYZER_VERSION || regionOf(e.cx, e.cz) != rk) continue;
            known.put(key(e.cx, e.cz), e);
            n++;
        }
        return n;
    }

    /** Is the chunk's region in memory (or has no file, so there's nothing to read)? */
    public boolean ready(int cx, int cz) {
        long rk = regionOf(cx, cz);
        return loaded.containsKey(rk) || !onDisk.contains(rk);
    }

    /** Can the survey tell what the chunk needs without reading its region (the region is ready or indexed)? */
    public boolean indexed(int cx, int cz) {
        long rk = regionOf(cx, cz);
        return ready(cx, cz) || !unindexed.contains(rk);
    }

    /** Asks for the chunk's region to be read (when it isn't ready). */
    public void want(int cx, int cz) {
        if (!ready(cx, cz)) wanted.add(regionOf(cx, cz));
    }

    /** The next region asked for, as {rx, rz}, or null. */
    public int[] nextWanted() {
        while (!wanted.isEmpty()) {
            long rk = wanted.first();
            if (loaded.containsKey(rk) || !onDisk.contains(rk)) {
                wanted.remove(rk);
                continue;
            }
            return new int[] {(int) (rk >> 32), (int) rk};
        }
        return null;
    }

    /**
     * Room for the background survey to read another region: under the cap, or few regions held. Over it, every
     * region held has unwritten changes (the rest were dropped), so the survey waits for the next save. Searches
     * read what they need regardless.
     */
    public boolean roomToLoad() {
        return bytes < capBytes || loaded.size() < keepRegions;
    }

    /** Reads and decodes a region file. Pure (the port aside): on a worker thread. */
    public static Loaded read(Files files, int rx, int rz) {
        byte[] data = files == null ? null : files.read(rx, rz);
        int schema = SurveyCodec.schema(data);
        List<SurveyRecord> recs = data == null ? null : SurveyCodec.decode(data);
        return new Loaded(rx, rz, recs, recs != null && schema != SurveyCodec.SCHEMA);
    }

    /**
     * A region read by {@link #read}, into memory, on the world's thread. Records of an older analyzer are dropped
     * (they'll be surveyed again); records stored meanwhile go over the file's. Returns how many records were
     * added; 0 when the region was in memory already.
     */
    public int install(Loaded l) {
        long rk = regionKey(l.rx, l.rz);
        wanted.remove(rk);
        if (loaded.containsKey(rk)) return 0;
        loads++;
        Region g = new Region();
        int n = 0;
        if (l.records != null) {
            for (SurveyRecord r : l.records) {
                if (r.analyzer != SurveyRecord.ANALYZER_VERSION || regionOf(r.cx, r.cz) != rk) continue;
                r.version = ++nextVersion;
                g.records.put(key(r.cx, r.cz), r);
                n++;
            }
        }
        Map<Long, SurveyRecord> p = pending.remove(rk);
        if (p != null) {
            for (Map.Entry<Long, SurveyRecord> e : p.entrySet()) g.records.put(e.getKey(), e.getValue());
        }
        // The index for this region becomes what was read; a dirty mark on a chunk with no record meant nothing.
        for (int dz = 0; dz < REGION; dz++)
            for (int dx = 0; dx < REGION; dx++) {
                long k = key(l.rx * REGION + dx, l.rz * REGION + dz);
                SurveyRecord r = g.records.get(k);
                if (r != null) {
                    known.put(k, SurveyCodec.Entry.of(r));
                } else {
                    known.remove(k);
                    dirty.remove(k);
                }
            }
        for (SurveyRecord r : g.records.values()) g.bytes += r.heapBytes();
        if (p != null) {
            for (SurveyRecord r : p.values()) bytes -= r.heapBytes();
        }
        bytes += g.bytes;
        loaded.put(rk, g);
        unindexed.remove(rk);
        if (l.old || p != null) changedRegions.add(rk);
        evict();
        return n;
    }

    /** Reads a region at once, on this thread (no workers; tests; the final save). */
    public int loadNow(int rx, int rz) {
        return install(read(files, rx, rz));
    }

    /** Reads every region that has records waiting to be written over it (before a final save). */
    public void loadPendingNow() {
        for (long rk : new ArrayList<>(pending.keySet())) loadNow((int) (rk >> 32), (int) rk);
    }

    /** Drops unchanged regions, least recently used first, while over the cap; never the most recent few. */
    private void evict() {
        if (bytes <= capBytes || loaded.size() <= keepRegions) return;
        List<Long> order = new ArrayList<>(loaded.keySet());
        for (int i = 0; i < order.size() - keepRegions && bytes > capBytes; i++) {
            long rk = order.get(i);
            if (changedRegions.contains(rk) || saving.contains(rk) || !onDisk.contains(rk)) continue;
            Region g = loaded.remove(rk);
            bytes -= g.bytes;
        }
    }

    /**
     * Loads a whole region file's bytes (tests, and old callers): its records go into their regions, which count
     * as read. Returns how many records were loaded.
     */
    public int loadRegion(byte[] data) {
        List<SurveyRecord> recs = data == null ? null : SurveyCodec.decode(data);
        if (recs == null) return 0;
        boolean old = SurveyCodec.schema(data) != SurveyCodec.SCHEMA;
        Map<Long, List<SurveyRecord>> byRegion = new LinkedHashMap<>();
        for (SurveyRecord r : recs) byRegion.computeIfAbsent(regionOf(r.cx, r.cz), k -> new ArrayList<>()).add(r);
        int n = 0;
        for (Map.Entry<Long, List<SurveyRecord>> e : byRegion.entrySet()) {
            long rk = e.getKey();
            onDisk.add(rk);
            n += install(new Loaded((int) (rk >> 32), (int) rk, e.getValue(), old));
        }
        return n;
    }

    // ---------------------------------------------------------------------------------------------------
    // Records
    // ---------------------------------------------------------------------------------------------------

    /**
     * The chunk's record, or null. When its region isn't read yet, asks for it ({@link #want}) and answers null
     * (or a record stored since): a reader that can't wait takes another way, as for a chunk not surveyed.
     */
    public SurveyRecord get(int cx, int cz) {
        long rk = regionOf(cx, cz);
        Region g = loaded.get(rk);
        if (g != null) return g.records.get(key(cx, cz));
        want(cx, cz);
        Map<Long, SurveyRecord> p = pending.get(rk);
        return p == null ? null : p.get(key(cx, cz));
    }

    /** As {@link #get}, but asks for nothing and doesn't count as a use. */
    public SurveyRecord peek(int cx, int cz) {
        long rk = regionOf(cx, cz);
        Region g = loaded.get(rk);
        if (g == null) {
            for (Map.Entry<Long, Region> e : loaded.entrySet()) {
                if (e.getKey() == rk) g = e.getValue();
            }
        }
        if (g != null) return g.records.get(key(cx, cz));
        Map<Long, SurveyRecord> p = pending.get(rk);
        return p == null ? null : p.get(key(cx, cz));
    }

    /** What the index says of the chunk's record: null when it has none, or isn't known (see {@link #indexed}). */
    public SurveyCodec.Entry known(int cx, int cz) {
        return known.get(key(cx, cz));
    }

    /** True when the chunk has (or, its region unread and unindexed, may have) a record. Reads nothing. */
    public boolean has(int cx, int cz) {
        if (known.containsKey(key(cx, cz))) return true;
        return !indexed(cx, cz);
    }

    /** Stores (or replaces) a record: it gets a new version, its chunk is clean, its region is due for writing. */
    public void put(SurveyRecord r) {
        r.version = ++nextVersion;
        long k = key(r.cx, r.cz), rk = regionOf(r.cx, r.cz);
        dirty.remove(k);
        changedRegions.add(rk);
        known.put(k, SurveyCodec.Entry.of(r));
        Region g = loaded.get(rk);
        if (g == null && !onDisk.contains(rk)) {
            g = new Region();
            loaded.put(rk, g);
        }
        if (g != null) {
            SurveyRecord old = g.records.put(k, r);
            long d = r.heapBytes() - (old == null ? 0 : old.heapBytes());
            g.bytes += d;
            bytes += d;
            return;
        }
        SurveyRecord old = pending.computeIfAbsent(rk, x -> new HashMap<>()).put(k, r);
        bytes += r.heapBytes() - (old == null ? 0 : old.heapBytes());
        wanted.add(rk);
    }

    /** A record verified in place (source changed, content didn't): written again, same version. */
    public void touched(SurveyRecord r) {
        changedRegions.add(regionOf(r.cx, r.cz));
        known.put(key(r.cx, r.cz), SurveyCodec.Entry.of(r));
    }

    public void markDirty(int cx, int cz) {
        dirty.add(key(cx, cz));
    }

    public boolean isDirty(int cx, int cz) {
        return dirty.contains(key(cx, cz));
    }

    /** Records known: loaded, pending, and listed by the files' indexes (not those of unread older files). */
    public int count() {
        return known.size();
    }

    /** Records in memory (loaded regions and pending), for status lines. */
    public int loadedCount() {
        int n = 0;
        for (Region g : loaded.values()) n += g.records.size();
        for (Map<Long, SurveyRecord> p : pending.values()) n += p.size();
        return n;
    }

    /** Regions in memory. */
    public int loadedRegions() {
        return loaded.size();
    }

    /** The region's records in memory, in (cz, cx) order. */
    public List<SurveyRecord> region(int rx, int rz) {
        List<SurveyRecord> out = new ArrayList<>();
        Region g = loaded.get(regionKey(rx, rz));
        if (g == null) return out;
        for (int cz = rz * REGION; cz < rz * REGION + REGION; cz++)
            for (int cx = rx * REGION; cx < rx * REGION + REGION; cx++) {
                SurveyRecord r = g.records.get(key(cx, cz));
                if (r != null) out.add(r);
            }
        return out;
    }

    /**
     * Regions with changes since the last call that can be written now, as (rx, rz), in key order. A region whose
     * file isn't read yet stays changed (and asked for) until it is. Unchanged regions over the cap are then dropped.
     */
    public List<int[]> takeChangedRegions() {
        List<int[]> out = new ArrayList<>();
        saving.clear();
        for (long k : new ArrayList<>(changedRegions)) {
            if (!loaded.containsKey(k)) {
                if (onDisk.contains(k)) {
                    wanted.add(k);
                    continue;
                }
                changedRegions.remove(k);
                continue;
            }
            out.add(new int[] {(int) (k >> 32), (int) k});
            changedRegions.remove(k);
            onDisk.add(k);
            saving.add(k);
        }
        evict();
        return out;
    }

    /**
     * The regions {@link #takeChangedRegions} handed out are written: they may be dropped again, now rather than at
     * the next save (Integrated Test copy, 2026-11-11: held a minute longer, they kept the store over its cap).
     */
    public void saved() {
        saving.clear();
        evict();
    }

    /** A region file's bytes (an empty region writes an empty file). */
    public byte[] encodeRegion(int rx, int rz) {
        return SurveyCodec.encode(region(rx, rz));
    }

    // ---------------------------------------------------------------------------------------------------
    // Stitched graphs
    // ---------------------------------------------------------------------------------------------------

    private static String areaKey(int cx0, int cz0, int cx1, int cz1) {
        return cx0 + "," + cz0 + "," + cx1 + "," + cz1;
    }

    /** A fingerprint of which records (and which versions of them) cover the area. */
    public long signature(int cx0, int cz0, int cx1, int cz1) {
        long h = 1469598103934665603L;
        for (int cz = cz0; cz <= cz1; cz++)
            for (int cx = cx0; cx <= cx1; cx++) {
                SurveyRecord r = peek(cx, cz);
                long v = r == null ? 0 : r.version;
                h = (h ^ v) * 1099511628211L;
                h = (h ^ (cx * 31L + cz)) * 1099511628211L;
            }
        return h;
    }

    /** The cached graph for exactly this area, if no record in it has changed since; else null. */
    public Network stitched(int cx0, int cz0, int cx1, int cz1) {
        String k = areaKey(cx0, cz0, cx1, cz1);
        Stitched s = stitched.get(k);
        if (s == null) return null;
        if (s.signature != signature(cx0, cz0, cx1, cz1)) {
            stitched.remove(k);
            return null;
        }
        stitched.remove(k);
        stitched.put(k, s);
        return s.network;
    }

    public void putStitched(int cx0, int cz0, int cx1, int cz1, long signature, Network n) {
        String k = areaKey(cx0, cz0, cx1, cz1);
        stitched.remove(k);
        stitched.put(k, new Stitched(signature, n));
        while (stitched.size() > STITCHED_KEEP) {
            String eldest = stitched.keySet().iterator().next();
            stitched.remove(eldest);
        }
    }

    /** True once, for a cached graph: the caller then adds the area's built rooms to it (they're kept with it). */
    public boolean claimRooms(int cx0, int cz0, int cx1, int cz1) {
        Stitched s = stitched.get(areaKey(cx0, cz0, cx1, cz1));
        if (s == null || s.roomsAdded) return false;
        s.roomsAdded = true;
        return true;
    }

    /** Every known record's chunk, for tests and status lines. */
    public List<long[]> chunks() {
        List<long[]> out = new ArrayList<>();
        for (SurveyCodec.Entry e : known.values()) out.add(new long[] {e.cx, e.cz});
        Collections.sort(out, (a, b) -> a[1] != b[1] ? Long.compare(a[1], b[1]) : Long.compare(a[0], b[0]));
        return out;
    }
}
