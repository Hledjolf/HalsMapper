package halsmapper.core.survey;

import halsmapper.core.dnc.BaselineColumn;
import halsmapper.core.network.ChunkSurvey;
import halsmapper.core.network.SurveyRecord;
import halsmapper.core.work.Cost;
import halsmapper.core.work.LockedInParts;
import halsmapper.core.work.Pace;
import halsmapper.core.work.Slice;
import halsmapper.core.world.SectionData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Surveys chunks (V1.1 §2.9.3): either the {@link Survey}'s own order (the background job), or a given list (a
 * cold search's chunks, at normal priority). Per chunk:
 * <ol>
 *   <li><b>copy</b> the chunk and its eight neighbours' columns into a {@link Snapshot}, one section per grain,
 *       reusing sections a neighbouring chunk's halo already copied; a column nobody has loaded comes from the
 *       world generator instead (§2.9.4), polled, at most {@link Survey.Settings#maxGenerating} at once;</li>
 *   <li><b>analyse</b>: with worker threads, ask {@link Slice#workerRoom()} on the step that returns COMPUTE (the
 *       copies wait while the queue is full); without, the same analysis as game-thread steps (the sliced
 *       path);</li>
 *   <li><b>zones</b>: the generator's zone and biome per surface cell ({@link Survey#zones}), asked when the chunk
 *       is started and polled here, on the world's thread, never by the analysis;</li>
 *   <li><b>store</b> the record.</li>
 * </ol>
 * A chunk whose record came from the generator and that has since loaded is <b>verified</b> instead: its live
 * sections' key hashes against the record's. Equal: the record becomes {@code generated}; else it's surveyed.
 */
public final class SurveyJob implements LockedInParts {
    /** Told once when the runner has no worker threads, so the operator can be told (V1.1 §2.9.3). */
    public interface NoWorkers {
        void noWorkers();
    }

    private static final int COPY = 0, VERIFY = 1, ANALYSE = 2, SLICED = 3, WAIT = 4, ZONES = 5, PACK = 6;
    /** Packing one section of a record (sliced path): about 0.3 ms in tests. */
    static final long PACK_MICROS = 800;
    private halsmapper.core.network.SurveyCodec.Packing packing;

    private final Survey sv;
    private final List<int[]> explicit;
    private final int maxChunks;
    private final NoWorkers noWorkers;
    private int explicitNext;
    private int done;

    private int[] target;
    private Survey.Need need;
    private Snapshot snap;
    private final List<int[]> cols = new ArrayList<>();
    private int colIdx;
    private int sy;
    private boolean centreGenerated;
    private final Map<Long, Integer> tickets = new HashMap<>();
    private int mode;
    private ChunkSurvey sliced;
    private Supplier<Object> comp;
    private final SectionData scratch;
    private String failure;

    /** The background job: the survey's own order, at most {@code maxChunks} chunks, then DONE. */
    public static SurveyJob background(Survey sv, int maxChunks, NoWorkers noWorkers) {
        return new SurveyJob(sv, null, maxChunks, noWorkers);
    }

    /** A cold job for these chunks ({cx, cz} each), skipping any that need nothing or can't be had. */
    public static SurveyJob chunks(Survey sv, List<int[]> chunks, NoWorkers noWorkers) {
        return new SurveyJob(sv, new ArrayList<>(chunks), Integer.MAX_VALUE, noWorkers);
    }

    private SurveyJob(Survey sv, List<int[]> explicit, int maxChunks, NoWorkers noWorkers) {
        this.sv = sv;
        this.explicit = explicit;
        this.maxChunks = maxChunks;
        this.noWorkers = noWorkers;
        this.scratch = new SectionData(sv.size());
    }

    public int chunksDone() {
        return done;
    }

    @Override
    public String failure() {
        return failure;
    }

    @Override
    public Supplier<Object> computation() {
        Supplier<Object> c = comp;
        comp = null;
        return c;
    }

    private int[] pick() {
        if (explicit == null) return done >= maxChunks ? null : sv.next();
        while (explicitNext < explicit.size()) {
            int[] c = explicit.get(explicitNext++);
            // LOAD: the area's region was dropped since it was read; it's read again before the stitch.
            Survey.Need n = sv.need(c[0], c[1]);
            if (n != Survey.Need.NONE && n != Survey.Need.LOAD) return c;
        }
        return null;
    }

    private void start(int[] c) {
        target = c;
        need = sv.need(c[0], c[1]);
        snap = Snapshot.like(sv.live);
        cols.clear();
        cols.add(new int[] {c[0], c[1]});
        if (need == Survey.Need.SURVEY) addNeighbours();
        colIdx = 0;
        sy = sv.live.minSection();
        centreGenerated = false;
        given.clear();
        mode = COPY;
        if (need == Survey.Need.SURVEY) askZones();
    }

    /** The record waiting for its zones, and the cells' answers so far (null = still pending). */
    private SurveyRecord analysed;
    private String[][] zoneAnswers;

    /** Starts the generator's zone lookups for the target's surface cells, so they run while it's copied. */
    private void askZones() {
        zoneAnswers = null;
        if (sv.zones == null) return;
        int size = sv.size(), cells = (size + SurveyRecord.Surface.CELL - 1) / SurveyRecord.Surface.CELL;
        zoneAnswers = new String[cells * cells][];
        pollZones();
    }

    /** Polls every unanswered cell once; true when all have answered. */
    private boolean pollZones() {
        if (zoneAnswers == null) return true;
        int size = sv.size(), cells = (size + SurveyRecord.Surface.CELL - 1) / SurveyRecord.Surface.CELL;
        boolean all = true;
        for (int c = 0; c < zoneAnswers.length; c++) {
            if (zoneAnswers[c] != null) continue;
            int lx = Math.min((c % cells) * SurveyRecord.Surface.CELL + SurveyRecord.Surface.CELL / 2, size - 1);
            int lz = Math.min((c / cells) * SurveyRecord.Surface.CELL + SurveyRecord.Surface.CELL / 2, size - 1);
            String[] a = sv.zones.zoneBiome(target[0] * size + lx, target[1] * size + lz);
            if (a == halsmapper.core.network.SurfaceZones.PENDING) all = false;
            else zoneAnswers[c] = a;
        }
        return all;
    }

    /** The analysis is done: the record waits for its zones (if asked), then is stored. */
    private void analysed(SurveyRecord r) {
        analysed = r;
        mode = ZONES;
    }

    /** Stores the analysed record once its zones are in; false while they're pending. */
    private boolean storeAnalysed() {
        if (!pollZones()) return false;
        SurveyRecord r = analysed;
        analysed = null;
        if (zoneAnswers != null && r.surface != null) {
            for (int c = 0; c < zoneAnswers.length; c++) {
                String[] a = zoneAnswers[c];
                if (a == null || a.length < 2) continue;
                r.surface.setZoneBiome(c, a[0], a[1]);
            }
        }
        zoneAnswers = null;
        sv.store.put(r);
        finishTarget();
        return true;
    }

    private void addNeighbours() {
        for (int[] d : SurveyRecord.NEIGHBOURS) cols.add(new int[] {target[0] + d[0], target[1] + d[1]});
    }

    private void finishTarget() {
        for (int t : tickets.values()) {
            if (sv.generator != null) sv.generator.release(t);
        }
        tickets.clear();
        analysed = null;
        zoneAnswers = null;
        target = null;
        snap = null;
        sliced = null;
        packing = null;
        done++;
    }

    /** Diagnostics: the longest time each part of a step took ({@link #timings}). */
    private final halsmapper.core.work.PartTimes parts = new halsmapper.core.work.PartTimes("pick", "copy", "verify", "sliced", "store", "load");

    /** The longest time each part of a step took, for diagnostics. */
    public String timings() {
        return parts.toString();
    }

    /** Where the job is, for measuring tests: the mode and, on the sliced path, the analysis's place. */
    public String state() {
        return "mode " + mode + (mode == SLICED && sliced != null ? " " + sliced.state() : "");
    }

    /** A region being read on a worker for the store, or null. */
    private int[] loading;

    /**
     * The background job reads the regions the store asks for (V1.1 §2.9: lazily, under its cap): on a worker,
     * or, without one, a whole region in one step. Returns null when there's nothing to read now.
     */
    private Status loadRegion(Slice slice) {
        if (loading != null) {
            loading = null;
            Object r = slice.result();
            if (r instanceof SurveyStore.Loaded) sv.store.install((SurveyStore.Loaded) r);
            return null;
        }
        int[] w = sv.store.nextWanted();
        if (w == null || !sv.store.roomToLoad()) return null;
        if (!slice.workersAvailable()) {
            if (noWorkers != null) noWorkers.noWorkers();
            sv.store.loadNow(w[0], w[1]);
            return progress(slice);
        }
        if (!slice.workerRoom()) return progress(slice);
        final SurveyStore.Files f = sv.store.files();
        comp = () -> SurveyStore.read(f, w[0], w[1]);
        loading = w;
        return Status.COMPUTE;
    }

    /** The section to read next, outside the lock, as {cx, sy, cz}; null when there's none. */
    private int[] toRead;

    @Override
    public Status step(Slice slice) {
        return step(slice, HELD);
    }

    /**
     * Under the lock but for reading the world: a section read is the job's longest grain, it touches only the job's own
     * copy, and now and then the game keeps it waiting (2.4 s on Hal's Test Server, 2026-12-29).
     */
    @Override
    public Status step(Slice slice, Guard lock) {
        pace.begin();
        while (true) {
            Status s = lock.under(() -> guarded(slice));
            if (s != null) return s;
            int[] at = toRead;
            long t = Cost.mark(slice);
            Snapshot.Compact c = sv.live.read(at[0], at[1], at[2], scratch) ? Snapshot.Compact.of(scratch) : null;
            parts.note(1, t, slice);
            grainCost.measure(t, slice);
            lock.under(() -> {
                snap.putCompact(at[0], at[1], at[2], c);
                sv.cache(at[0], at[1], at[2], c);
                return null;
            });
            toRead = null;
            sy++;
        }
    }

    /** A step's work under the lock: its status, or null when {@link #toRead} is to be read first. */
    private Status guarded(Slice slice) {
        while (true) {
            if (target == null && explicit == null) {
                long t = slice.microsLeft();
                Status ls = loadRegion(slice);
                parts.note(5, t, slice);
                if (ls != null) return ls;
            }
            if (target == null) {
                long t = slice.microsLeft();
                int[] c = pick();
                if (c == Survey.NOT_YET) return progress(slice);
                if (c == null) {
                    slice.progress(done, explicit == null ? -1 : explicit.size());
                    return Status.DONE;
                }
                start(c);
                parts.note(0, t, slice);
            }
            switch (mode) {
                case COPY: {
                    long t = slice.microsLeft();
                    Status s = copy(slice);
                    parts.note(1, t, slice);
                    if (s != null) return s;
                    if (toRead != null) return null;
                    mode = need == Survey.Need.VERIFY ? VERIFY : ANALYSE;
                    break;
                }
                case VERIFY: {
                    // One section per grain: each is a full hash of its cells.
                    if (!fits(slice)) return progress(slice);
                    long t = slice.microsLeft();
                    int v = verifyStep();
                    parts.note(2, t, slice);
                    grainCost.measure(t, slice);
                    if (v == 0) break;
                    if (v > 0) {
                        finishTarget();
                    } else {
                        need = Survey.Need.SURVEY;
                        addNeighbours();
                        mode = COPY;
                        askZones();
                    }
                    break;
                }
                case ANALYSE: {
                    SurveyRecord.Source src = centreGenerated ? SurveyRecord.Source.GENERATED_UNVERIFIED : SurveyRecord.Source.LIVE;
                    if (!slice.workersAvailable()) {
                        if (noWorkers != null) noWorkers.noWorkers();
                        sliced = new ChunkSurvey(snap, target[0], target[1], sv.params, src);
                        mode = SLICED;
                        break;
                    }
                    if (!slice.workerRoom()) return progress(slice);
                    final Snapshot copy = snap;
                    final int cx = target[0], cz = target[1];
                    // Packed on the worker: the store keeps records packed (about 30 KB, not 1.6 MB of arrays).
                    comp = () -> ChunkSurvey.analyse(copy, cx, cz, sv.params, src).pack();
                    mode = WAIT;
                    return Status.COMPUTE;
                }
                case SLICED: {
                    long t = slice.microsLeft();
                    Status ss = sliced.step(slice, pace);
                    parts.note(3, t, slice);
                    if (ss != Status.DONE) return progress(slice);
                    packing = new halsmapper.core.network.SurveyCodec.Packing(sliced.record());
                    mode = PACK;
                    break;
                }
                case PACK: {
                    // A section per grain, as the sliced analysis itself.
                    boolean done = false;
                    while (!done && pace.room(slice, PACK_MICROS)) done = packing.step();
                    if (!done) return progress(slice);
                    analysed(packing.record());
                    packing = null;
                    break;
                }
                case ZONES:
                    if (!storeAnalysed()) return progress(slice);
                    break;
                default: {
                    Object r = slice.result();
                    if (!(r instanceof SurveyRecord)) {
                        failure = "survey analysis gave no record";
                        return Status.FAILED;
                    }
                    long t = slice.microsLeft();
                    analysed((SurveyRecord) r);
                    if (!storeAnalysed()) {
                        parts.note(4, t, slice);
                        return progress(slice);
                    }
                    parts.note(4, t, slice);
                    if (slice.expired()) return progress(slice);
                }
            }
        }
    }

    /**
     * A section copy (read and compact) or a section hash costs about this much of the world thread (survey smoke
     * run, 2026-11-10: a read is about 0.4 ms).
     */
    static final long GRAIN_MICROS = 700;

    /**
     * A copy or hash grain on this thread, measured. The least estimate allows an overrun under CommandDeck's
     * strict threshold (200 µs); the measured one doesn't need to (it leans to the slow side). The self-test of
     * 2026-11-11 read a section in about 1 ms on average, so a fixed 0.55 ms let grains start that didn't fit.
     */
    private final Cost grainCost = new Cost(GRAIN_MICROS - 150);

    /**
     * Start a grain only when it fits the slice, or when it's the step's first. Without a clock (tests), the slice's
     * own expiry decides.
     */
    private boolean fits(Slice slice) {
        return pace.room(slice, grainCost);
    }

    /** Shared with the sliced analysis, so "first grain of the step" covers both. */
    private final Pace pace = new Pace();

    private Status progress(Slice slice) {
        slice.progress(done, explicit == null ? -1 : explicit.size());
        return Status.CONTINUE;
    }

    /** Columns that can't be had this time (the generator refused or failed): left unknown. */
    private final java.util.Set<Long> given = new java.util.HashSet<>();

    private boolean generatorUsable() {
        return sv.generator != null && sv.settings.generatorCopies;
    }

    private void useGenerated(int[] col, List<SectionData> sections) {
        for (SectionData d : sections) snap.putRaw(d);
        snap.markColumn(col[0], col[1]);
        if (col[0] == target[0] && col[1] == target[1]) centreGenerated = true;
    }

    /**
     * Copies the columns until all are had (returns null; also null when {@link #toRead} says a section is to be read) or the slice runs out / generator copies are pending
     * (CONTINUE). Generator requests for every column that needs one go out first (up to the in-flight limit),
     * live columns are copied while they're generated, and generated columns are kept for the neighbours' halos.
     */
    private Status copy(Slice slice) {
        // 1. Generated columns: from the cache, or requested.
        if (generatorUsable()) {
            for (int[] col : cols) {
                long k = Snapshot.colKey(col[0], col[1]);
                if (snap.hasColumn(col[0], col[1]) || given.contains(k) || sv.live.isLoaded(col[0], col[1])) continue;
                List<SectionData> cached = sv.generatedColumn(col[0], col[1]);
                if (cached != null) {
                    useGenerated(col, cached);
                    continue;
                }
                if (!tickets.containsKey(k) && tickets.size() < sv.settings.maxGenerating) {
                    int t = sv.generator.request(col[0], col[1], null);
                    if (t < 0) {
                        given.add(k);
                    } else {
                        tickets.put(k, t);
                    }
                }
            }
        }
        // 2. Live columns, a section per grain.
        while (colIdx < cols.size()) {
            int[] col = cols.get(colIdx);
            if (snap.hasColumn(col[0], col[1]) || !sv.live.isLoaded(col[0], col[1])) {
                colIdx++;
                sy = sv.live.minSection();
                continue;
            }
            while (sy <= sv.live.maxSection()) {
                if (sv.isCached(col[0], sy, col[1])) {
                    snap.putCompact(col[0], sy, col[1], sv.cached(col[0], sy, col[1]));
                    sy++;
                    continue;
                }
                if (!fits(slice)) return progress(slice);
                toRead = new int[] {col[0], sy, col[1]};
                return null;
            }
            snap.markColumn(col[0], col[1]);
            colIdx++;
            sy = sv.live.minSection();
        }
        // 3. Generator answers. Kept as they are (already private copies): compacting would cost the world thread.
        List<Long> finished = new ArrayList<>();
        for (Map.Entry<Long, Integer> e : tickets.entrySet()) {
            BaselineColumn b = sv.generator.poll(e.getValue());
            if (b.status == BaselineColumn.Status.PENDING) continue;
            int[] col = {b.cx, b.cz};
            if (b.status == BaselineColumn.Status.READY) {
                List<SectionData> sections = new ArrayList<>();
                for (int s = sv.live.minSection(); s <= sv.live.maxSection(); s++) {
                    SectionData d = b.section(s);
                    if (d != null) sections.add(d);
                }
                useGenerated(col, sections);
                sv.cacheGenerated(b.cx, b.cz, sections);
            } else {
                given.add(e.getKey());
            }
            sv.generator.release(e.getValue());
            finished.add(e.getKey());
        }
        for (Long k : finished) tickets.remove(k);
        // Done when every column is had, given up on, or not available at all.
        for (int[] col : cols) {
            long k = Snapshot.colKey(col[0], col[1]);
            if (snap.hasColumn(col[0], col[1]) || given.contains(k)) continue;
            if (sv.live.isLoaded(col[0], col[1])) return progress(slice);
            if (generatorUsable()) return progress(slice);
        }
        return null;
    }

    private int verifySy = Integer.MIN_VALUE;

    /**
     * One section of the loaded centre column's key hashes against the record's (V1.1 §2.9.4; HM-009 item 2).
     * Returns 0 while going, 1 when every section matched (the record is now {@code generated}), -1 on a mismatch.
     */
    private int verifyStep() {
        SurveyRecord r = sv.store.get(target[0], target[1]);
        if (r == null || !snap.hasColumn(target[0], target[1])) return -1;
        if (verifySy == Integer.MIN_VALUE) verifySy = sv.live.minSection();
        if (verifySy > sv.live.maxSection()) {
            verifySy = Integer.MIN_VALUE;
            r.source = SurveyRecord.Source.GENERATED;
            sv.store.touched(r);
            return 1;
        }
        int y = verifySy++;
        snap.read(target[0], y, target[1], scratch);
        int[] h = ChunkSurvey.sectionHash(scratch, sv.live.blocks());
        int i = 2 * (y - r.minSection);
        if (i < 0 || i + 1 >= r.hashes.length || r.hashes[i] != h[0] || r.hashes[i + 1] != h[1]) {
            verifySy = Integer.MIN_VALUE;
            return -1;
        }
        return 0;
    }
}
