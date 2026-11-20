package halsmapper.core.scan;

import halsmapper.core.inventory.ChunkRecord;
import halsmapper.core.inventory.Inventory;
import halsmapper.core.inventory.SectionSummary;
import halsmapper.core.work.Cost;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.SectionData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A scan as a resumable job (design V1.0 §1, §1.4): sections in band-and-ring order ({@link ScanOrder}),
 * one section read per grain, results streamed to a {@link Listener} as each section is summarized.
 *
 * <ul>
 *   <li>Sections already in the inventory and valid cost nothing. Ones older than the recheck time are read
 *       and re-hashed, and summarized again only if the hash changed (§2.4).</li>
 *   <li>Unloaded chunks are parked and retried; after {@link ScanRequest#parkMillis} they're reported in
 *       {@link #notLoaded()} (§1.3). Reading never forces a load.</li>
 *   <li>Exposure along a face waits for the neighbour. It's finished as soon as the neighbour is scanned in
 *       this job, or at the end by reading neighbours outside the scan (one grain each). The listener may
 *       therefore see a section twice: first with pending faces, then complete; it should replace.</li>
 * </ul>
 */
public final class ScanJob implements Stepper {
    public interface Listener {
        /** A section summary, new or updated; {@code bandRank} is its band's place in the order (0 = the centre's). */
        void section(SectionSummary s, int bandRank);

        /** The first time this job touches a loaded chunk: the adapter can refresh spawners and prefab hits here. */
        default void chunk(ChunkRecord record) {}
    }

    private final ScanRequest req;
    private final ChunkSource src;
    private final Inventory inv;
    private final Clock clock;
    private final Listener listener;
    private final int b0;
    private final List<int[]> order = new ArrayList<>(); // {cx, sy, cz, bandRank}
    private final int bandCount;
    private int next;
    private final LinkedHashMap<Long, long[]> parked = new LinkedHashMap<>(); // key -> {cx, sy, cz, rank, since}
    private final List<int[]> notLoaded = new ArrayList<>();
    private final Map<Long, FaceMask[]> faces = new HashMap<>();
    private final TreeMap<Long, Object[]> pending = new TreeMap<>(); // key -> {summary, pending, rank}
    private final Set<Long> chunksTouched = new HashSet<>();
    /** Pending faces whose loaded neighbour couldn't be read: key * 8 + face. Not retried in this job. */
    private final Set<Long> unreadable = new HashSet<>();
    private final SectionData scratch;
    private int sectionsRead;
    private int currentRank;
    private final int size;
    private final int minSection;
    private final int maxSection;
    private final String build;
    /** Sections read this step, waiting to be summarized (on a worker, or inline). */
    private List<Read> batch = new ArrayList<>();
    /** The batch out on a worker; its results arrive with the next step's {@link Slice#result()}. */
    private List<Read> computing;
    /** Copies to reuse, so a scan doesn't allocate half a megabyte per section. */
    private final List<SectionData> spare = new ArrayList<>();
    /** Running estimate of one read-and-summarize grain on this thread, in microseconds (measured from the slice). */
    private long grainMicros = 3000;

    /** Finished worker results still to apply here, in order. */
    private final List<Read> toApply = new ArrayList<>();
    /** One section's result applied (inventory, faces, listener), in microseconds, for the slice check. */
    static final long APPLY_MICROS = 1000;

    /** Most sections handed to a worker at once. */
    static final int MAX_BATCH = 16;
    /** A section read (the copy), in microseconds, for deciding whether one more fits the slice: the least estimate. */
    static final long READ_MICROS = 600;
    /** A section read on this thread, measured (the copy; or a neighbour's read and faces when finishing exposure). */
    private final Cost readCost = new Cost(READ_MICROS);
    /** One worker result applied here, measured. */
    private final Cost applyCost = new Cost(APPLY_MICROS);

    /**
     * One section read on the world thread and summarized afterwards: the copy and what's needed to decide, then
     * the result. Everything the computation reads is in here or in the job's own face map.
     */
    static final class Read {
        int[] it;
        long now;
        long tick;
        boolean recheck;
        SectionSummary old;
        boolean oldFinishable;
        SectionData data;
        // results
        boolean unchanged;
        FaceMask[] faces;
        SectionSummarizer.Output out;
    }

    public ScanJob(ScanRequest req, ChunkSource src, Inventory inv, Clock clock, Listener listener) {
        this.req = req;
        this.src = src;
        this.inv = inv;
        this.clock = clock;
        this.listener = listener;
        int size = src.sectionSize();
        this.size = size;
        this.minSection = src.minSection();
        this.maxSection = src.maxSection();
        this.build = src.build();
        this.scratch = new SectionData(size);
        this.b0 = Math.floorDiv(req.centre.y, size);
        int ccx = Math.floorDiv(req.centre.x, size), ccz = Math.floorDiv(req.centre.z, size);
        List<Integer> bands = ScanOrder.bands(b0, src.minSection(), src.maxSection(), req.bandsUp, req.bandsDown);
        List<int[]> chunks = ScanOrder.rings(ccx, ccz, req.radiusChunks);
        for (int sy : bands) {
            int rank = ScanOrder.rank(sy - b0);
            for (int[] c : chunks) order.add(new int[] {c[0], sy, c[1], rank});
        }
        this.bandCount = bands.size();
        inv.setBuild(src.build());
    }

    /**
     * Each step: apply a finished worker batch, then walk the order. A section that has to be read is copied here;
     * with worker threads, copies are batched and summarized on a worker ({@link Status#COMPUTE}, V1.1 §2.9.3);
     * without, each is summarized inline, started only when the slice has room for it. Results are applied in the
     * scan's order either way, so the summaries, faces and listener calls are the same.
     */
    @Override
    public Status step(Slice slice) {
        if (computing != null) {
            // The computation fills the reads in place; result() is called only to rethrow what it threw.
            slice.result();
            toApply.addAll(computing);
            computing = null;
        }
        boolean didWork = false;
        // A finished batch is applied a section at a time within the slice (the listener feeds finders, which can
        // take a while), and in order, before anything new is read.
        while (!toApply.isEmpty()) {
            if (didWork && (slice.expired() || !applyCost.fits(slice))) {
                slice.progress(next, order.size());
                return Status.CONTINUE;
            }
            long t = Cost.mark(slice);
            Read r = toApply.remove(0);
            apply(r);
            recycle(r);
            applyCost.measure(t, slice);
            didWork = true;
        }
        boolean workers = slice.workersAvailable();
        while (true) {
            if (next < order.size()) {
                int[] it = order.get(next);
                if (costs(it)) {
                    if (workers) {
                        if (!batch.isEmpty() && (batch.size() >= MAX_BATCH || !readCost.fits(slice))) break;
                        if (batch.isEmpty() && (slice.expired() || (didWork && !readCost.fits(slice)))) break;
                    } else if (slice.expired() || (didWork && slice.microsLeft() < grainMicros)) {
                        break;
                    }
                    next++;
                    long before = slice.microsLeft();
                    Read r = prepare(it, clock.nowMillis());
                    if (r != null) handle(r, workers);
                    if (workers) {
                        if (r != null) readCost.measure(before, slice);
                    } else {
                        measure(before, slice.microsLeft());
                    }
                    didWork = true;
                    continue;
                }
                if (!batch.isEmpty()) break; // keep the order: what's read is applied first
                next++;
                process(it, clock.nowMillis());
                continue;
            }
            if (!batch.isEmpty()) break;
            if (req.exposure && finishablePending() != null) {
                // Each may read a neighbour outside the scan: a read's worth of the slice, measured like one.
                if (slice.expired() || (didWork && !readCost.fits(slice))) break;
                long t = Cost.mark(slice);
                if (finishOne()) readCost.measure(t, slice);
                didWork = true;
                continue;
            }
            if (!parked.isEmpty()) {
                if (!retryParked(slice, workers, didWork)) break;
                didWork = true;
                if (!batch.isEmpty()) break;
                if (parked.isEmpty()) continue;
                break;
            }
            slice.progress(order.size(), order.size());
            return Status.DONE;
        }
        slice.progress(next, order.size());
        if (!batch.isEmpty()) {
            // The place on a worker is reserved in the step that hands the work over (CD-105).
            if (!slice.workerRoom()) return Status.CONTINUE;
            computing = batch;
            batch = new ArrayList<>();
            return Status.COMPUTE;
        }
        return Status.CONTINUE;
    }

    @Override
    public java.util.function.Supplier<Object> computation() {
        final List<Read> work = computing;
        if (work == null) return null;
        return () -> {
            compute(work);
            return work;
        };
    }

    /** Folds one inline grain's measured time into the estimate (an average leaning to the latest). */
    private void measure(long before, long after) {
        if (before == Long.MAX_VALUE || after == Long.MAX_VALUE) return;
        long used = before - after;
        // A slow grain counts at once (an overrun is a dear way to learn); faster ones average in.
        if (used > grainMicros) grainMicros = Math.max(grainMicros, Math.min(Cost.CAP, used));
        else if (used > 0) grainMicros = (grainMicros * 3 + used) / 4;
    }

    /** With workers, queue the read; without, summarize it now and apply it. */
    private void handle(Read r, boolean workers) {
        if (workers) {
            batch.add(r);
            return;
        }
        List<Read> one = new ArrayList<>(1);
        one.add(r);
        compute(one);
        apply(r);
        recycle(r);
    }

    private SectionData copyBuffer() {
        return spare.isEmpty() ? new SectionData(size) : spare.remove(spare.size() - 1);
    }

    private void recycle(Read r) {
        if (r.data != null && spare.size() < MAX_BATCH) spare.add(r.data);
        r.data = null;
    }

    private static long key(int cx, int sy, int cz) {
        return SectionSummary.sectionKey(cx, sy, cz);
    }

    /** True when processing this item would read a section. */
    private boolean costs(int[] it) {
        if (!src.isLoaded(it[0], it[2])) return false;
        return !cachedOk(it[0], it[1], it[2], clock.nowMillis());
    }

    private boolean cachedOk(int cx, int sy, int cz, long now) {
        if (inv.validity(cx, sy, cz, now) != Inventory.Validity.VALID) return false;
        return !req.exposure || finishableInPlace(inv.summary(cx, sy, cz));
    }

    /**
     * Exposure complete, or unfinished only on faces whose cells are still held in memory (V1.0 §1.4): such a
     * section isn't re-read; its open faces are finished when the neighbour loads. A summary loaded from disk with
     * open faces has no cells in memory, so it's read once more.
     */
    private static boolean finishableInPlace(SectionSummary s) {
        return s.pendingFaces == 0 || s.pending != null;
    }

    /** Puts a cached summary with open faces in line to be finished, so its faces close as neighbours load. */
    private void watchFaces(SectionSummary s, int rank) {
        if (req.exposure && s.pendingFaces != 0 && s.pending != null) {
            pending.put(key(s.cx, s.sy, s.cz), new Object[] {s, s.pending, rank});
        }
    }

    /** An item handled now: not loaded (parked or reported), cached, or read and summarized inline. */
    private void process(int[] it, long now) {
        Read r = prepare(it, now);
        if (r != null) handle(r, false);
    }

    /**
     * The world-thread half of an item: everything but the summary. Returns the read to summarize, or null when
     * the item was handled here (not loaded, cached, unreadable).
     */
    private Read prepare(int[] it, long now) {
        int cx = it[0], sy = it[1], cz = it[2], rank = it[3];
        currentRank = rank;
        if (!src.isLoaded(cx, cz)) {
            if (!req.waitForUnloaded) {
                reportNotLoaded(cx, cz);
            } else {
                parked.put(key(cx, sy, cz), new long[] {cx, sy, cz, rank, now});
            }
            return null;
        }
        touchChunk(cx, cz);
        if (cachedOk(cx, sy, cz, now)) {
            SectionSummary cached = inv.summary(cx, sy, cz);
            watchFaces(cached, rank);
            listener.section(cached, rank);
            return null;
        }
        Inventory.Validity v = inv.validity(cx, sy, cz, now);
        SectionData copy = copyBuffer();
        if (!src.read(cx, sy, cz, copy)) {
            spare.add(copy);
            parked.put(key(cx, sy, cz), new long[] {cx, sy, cz, rank, now});
            return null;
        }
        sectionsRead++;
        Read r = new Read();
        r.it = it;
        r.now = now;
        r.tick = clock.tick();
        r.data = copy;
        if (v == Inventory.Validity.NEEDS_RECHECK) {
            r.recheck = true;
            r.old = inv.summary(cx, sy, cz);
            r.oldFinishable = !req.exposure || finishableInPlace(r.old);
        }
        return r;
    }

    /**
     * The pure half: hashes and summaries over the copies, in order. Faces of sections earlier in the list are
     * seen through an overlay, exactly as if each had been applied before the next was summarized. Reads only the
     * copies, the block tables and the job's face map; never the game.
     */
    private void compute(List<Read> reads) {
        final Map<Long, FaceMask[]> overlay = new HashMap<>();
        SectionSummarizer.Neighbours nb = (cx, sy, cz, face) -> {
            int[] n = SectionSummarizer.across(cx, sy, cz, face);
            if (n[1] > maxSection) return FaceMask.allOpen(size);
            if (n[1] < minSection) return FaceMask.allClosed(size);
            long k = key(n[0], n[1], n[2]);
            FaceMask[] f = overlay.get(k);
            if (f == null) f = faces.get(k);
            return f == null ? null : f[SectionSummarizer.opposite(face)];
        };
        for (Read r : reads) {
            SectionData d = r.data;
            long k = key(d.cx, d.sy, d.cz);
            if (r.recheck) {
                int[] h = SectionSummarizer.contentHash(d, src.blocks(), src.fluids());
                if (h[0] == r.old.hashHi && h[1] == r.old.hashLo && r.oldFinishable) {
                    r.unchanged = true;
                    r.faces = SectionSummarizer.faces(d, src.blocks());
                    overlay.put(k, r.faces);
                    continue;
                }
            }
            r.out = SectionSummarizer.summarize(d, src.blocks(), src.fluids(), src.environments(), nb, r.tick, build);
            overlay.put(k, r.out.faces);
        }
    }

    /** The world-thread half after the summary: the inventory, the faces, the listener, waiting neighbours. */
    private void apply(Read r) {
        int cx = r.it[0], sy = r.it[1], cz = r.it[2], rank = r.it[3];
        currentRank = rank;
        long k = key(cx, sy, cz);
        if (r.unchanged) {
            inv.markChecked(cx, sy, cz, r.now);
            faces.put(k, r.faces);
            watchFaces(r.old, rank);
            listener.section(r.old, rank);
            return;
        }
        SectionSummarizer.Output out = r.out;
        inv.put(out.summary, r.now);
        faces.put(k, out.faces);
        if (out.pending != null) pending.put(k, new Object[] {out.summary, out.pending, rank});
        listener.section(out.summary, rank);
        // Neighbours scanned earlier that were waiting on this section's layers.
        for (int f = 0; f < 6; f++) {
            int[] n = SectionSummarizer.across(cx, sy, cz, f);
            Object[] p = pending.get(key(n[0], n[1], n[2]));
            if (p == null) continue;
            SectionSummary ns = (SectionSummary) p[0];
            if (SectionSummarizer.finishFace(ns, SectionSummarizer.opposite(f), out.faces[f])) {
                listener.section(ns, (Integer) p[2]);
            }
            if (ns.pendingFaces == 0) pending.remove(key(n[0], n[1], n[2]));
        }
    }

    /** The layer of the neighbour across {@code face} that touches (cx, sy, cz); null when unknown. */
    private FaceMask neighbourFace(int cx, int sy, int cz, int face) {
        int[] n = SectionSummarizer.across(cx, sy, cz, face);
        int size = src.sectionSize();
        if (n[1] > src.maxSection()) return FaceMask.allOpen(size);
        if (n[1] < src.minSection()) return FaceMask.allClosed(size);
        FaceMask[] f = faces.get(key(n[0], n[1], n[2]));
        return f == null ? null : f[SectionSummarizer.opposite(face)];
    }

    /** The first pending section with a face that can be finished now (its neighbour known or loaded). */
    private Long finishablePending() {
        for (Map.Entry<Long, Object[]> e : pending.entrySet()) {
            SectionSummary s = (SectionSummary) e.getValue()[0];
            for (int f = 0; f < 6; f++) {
                if ((s.pendingFaces & (1 << f)) == 0 || unreadable.contains(e.getKey() * 8 + f)) continue;
                int[] n = SectionSummarizer.across(s.cx, s.sy, s.cz, f);
                if (neighbourFace(s.cx, s.sy, s.cz, f) != null || src.isLoaded(n[0], n[2])) return e.getKey();
            }
        }
        return null;
    }

    /** Finishes one pending section's faces as far as it can; true when it read a neighbour to do so. */
    private boolean finishOne() {
        Long k = finishablePending();
        if (k == null) return false;
        boolean read = false;
        Object[] p = pending.get(k);
        SectionSummary s = (SectionSummary) p[0];
        boolean changed = false;
        for (int f = 0; f < 6; f++) {
            if ((s.pendingFaces & (1 << f)) == 0 || unreadable.contains(k * 8 + f)) continue;
            FaceMask m = neighbourFace(s.cx, s.sy, s.cz, f);
            if (m == null) {
                int[] n = SectionSummarizer.across(s.cx, s.sy, s.cz, f);
                if (!src.isLoaded(n[0], n[2])) continue;
                if (!src.read(n[0], n[1], n[2], scratch)) {
                    unreadable.add(k * 8 + f);
                    break;
                }
                sectionsRead++;
                read = true;
                faces.put(key(n[0], n[1], n[2]), SectionSummarizer.faces(scratch, src.blocks()));
                m = neighbourFace(s.cx, s.sy, s.cz, f);
                changed |= SectionSummarizer.finishFace(s, f, m);
                break; // one read per grain
            }
            changed |= SectionSummarizer.finishFace(s, f, m);
        }
        if (s.pendingFaces == 0) pending.remove(k);
        if (changed) listener.section(s, (Integer) p[2]);
        return read;
    }

    /** Retries parked sections. False when the slice ran out (or, with workers, the batch is full) first. */
    private boolean retryParked(Slice slice, boolean workers, boolean didWork) {
        long now = clock.nowMillis();
        for (long[] p : new ArrayList<>(parked.values())) {
            int cx = (int) p[0], sy = (int) p[1], cz = (int) p[2], rank = (int) p[3];
            long k = key(cx, sy, cz);
            if (src.isLoaded(cx, cz)) {
                int[] it = {cx, sy, cz, rank};
                if (costs(it)) {
                    if (workers ? batch.size() >= MAX_BATCH || (didWork && !readCost.fits(slice))
                        : slice.expired() || (didWork && slice.microsLeft() < grainMicros)) return false;
                    parked.remove(k);
                    long t = Cost.mark(slice);
                    Read r = prepare(it, now);
                    if (r != null) handle(r, workers);
                    if (r != null) {
                        if (workers) readCost.measure(t, slice);
                        else measure(t, slice.microsLeft());
                    }
                    didWork = true;
                    continue;
                }
                parked.remove(k);
                process(it, now);
            } else if (now - p[4] > req.parkMillis) {
                parked.remove(k);
                reportNotLoaded(cx, cz);
            }
        }
        return true;
    }

    private void reportNotLoaded(int cx, int cz) {
        for (int[] c : notLoaded) {
            if (c[0] == cx && c[1] == cz) return;
        }
        notLoaded.add(new int[] {cx, cz});
    }

    private void touchChunk(int cx, int cz) {
        if (chunksTouched.add(Inventory.chunkKey(cx, cz))) listener.chunk(inv.recordOrCreate(cx, cz));
    }

    /** Chunks given up on as not loaded, {cx, cz}, in the order found. */
    public List<int[]> notLoaded() {
        return notLoaded;
    }

    /** Sections actually read so far (cached ones don't count). */
    public int sectionsRead() {
        return sectionsRead;
    }

    /** Sections in the order (done or not). */
    public int total() {
        return order.size();
    }

    /** Sections handled so far. */
    public int done() {
        return next;
    }

    /** "level k of n": the band being scanned, 1-based. */
    public int level() {
        return Math.min(currentRank + 1, bandCount);
    }

    public int levels() {
        return bandCount;
    }

    /** Chunks parked now, waiting to load. */
    public int parkedCount() {
        return parked.size();
    }

    public int centreBand() {
        return b0;
    }
}
