package halsmapper.core.dnc;

import halsmapper.core.geom.Compass;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Detect New Construction for one player and radius (V1.0 §6), as a resumable job.
 *
 * <p>Phases: the generation-version check (§6.1 step 0); then, per chunk in rings around the player, ask the
 * generator for the chunk (at most {@link DncSettings#maxInFlight} in flight; a step only polls), run the
 * trust check one section per grain, then the diff one section per grain, and drop the baseline; then
 * cluster across the whole area; then shape and words, one cluster per grain. Progress is in chunks.
 *
 * <p>Generated data is never kept past its chunk's diff and never written anywhere.
 */
public final class DncJob implements Stepper {
    private enum Phase { INIT, COLLECT, CLUSTER, DESCRIBE, DONE }

    private static final class Slot {
        final int cx;
        final int cz;
        final int ticket;
        int waited;

        Slot(int cx, int cz, int ticket) {
            this.cx = cx;
            this.cz = cz;
            this.ticket = ticket;
        }
    }

    /** A fallback snapshot being read; {@code onNone} is the chunk's status if it can't be had. */
    private static final class FbSlot {
        final int cx;
        final int cz;
        final int ticket;
        final ChangeReport.ChunkStatus onNone;
        int waited;

        FbSlot(int cx, int cz, int ticket, ChangeReport.ChunkStatus onNone) {
            this.cx = cx;
            this.cz = cz;
            this.ticket = ticket;
            this.onNone = onNone;
        }
    }

    /** A baseline being worked through, section by section. */
    private static final class Work {
        final int cx;
        final int cz;
        BaselineColumn base;
        BaselineColumn.From from;
        int ticket;
        boolean trusting = true;
        int sy;
        /** Layers below this are prefetched into {@link #view} and ready to compute. */
        int prepared;
        /** The end (exclusive) of the layers out on a worker. */
        int batchEnd;
        final DeepCheck.Tally tally = new DeepCheck.Tally();
        WorldView view;

        Work(BaselineColumn base, BaselineColumn.From from, int ticket) {
            this.cx = base.cx;
            this.cz = base.cz;
            this.base = base;
            this.from = from;
            this.ticket = ticket;
        }
    }

    private final String player;
    private final Pos playerPos;
    private final ChunkSource live;
    private final GeneratorSource generator;
    private final BaselineFallback fallback;
    private final DncSettings settings;
    private final Lang lang;
    private final List<int[]> pending = new ArrayList<>();
    private final List<Slot> inFlight = new ArrayList<>();
    private final List<FbSlot> fallbackInFlight = new ArrayList<>();
    private final List<Work> ready = new ArrayList<>();
    private final int totalChunks;
    private final ChangeSet changes = new ChangeSet();
    private final ChangeReport report;

    private Phase phase = Phase.INIT;
    private String version;
    private boolean obscured;
    private Work current;
    private int chunksDone;
    private Clusterer clusterer;
    private int describeNext;
    private WorldView describeView;
    private boolean cancelled;
    private int peakInFlight;
    /** The view every chunk is read through, one at a time. */
    private WorldView jobView;
    /** The chunk whose layers are out on a worker, or null. */
    private Work computingFor;
    /** Running estimate of one inline compute grain (one layer's check or diff), in microseconds. */
    private long grainMicros = 4000;
    private final halsmapper.core.blocks.BlockTable blocks;
    private final int minSection;
    private final int maxSection;

    /** Most layers of one chunk handed to a worker at once (each holds up to nine sections in memory). */
    static final int MAX_LAYERS = 2;
    /** One section read on the world thread, in microseconds. */
    static final long READ_MICROS = 600;
    /** A prefetch grain, measured (on a server it was up to 2.7 ms, self-test 2026-11-11). */
    private final halsmapper.core.work.Cost readCost = new halsmapper.core.work.Cost(READ_MICROS);

    /**
     * @param radiusChunks clamped to 0..{@link DncSettings#maxRadius}
     * @param fallback     WorldBackup's snapshots, or null without WorldBackup
     */
    public DncJob(String player, Pos playerPos, int radiusChunks, ChunkSource live, GeneratorSource generator,
                  BaselineFallback fallback, DncSettings settings, Lang lang) {
        this.player = player;
        this.playerPos = playerPos;
        this.live = live;
        this.generator = generator;
        this.fallback = fallback;
        this.settings = settings;
        this.lang = lang;
        this.report = new ChangeReport(player, playerPos, changes);
        this.blocks = live.blocks();
        this.minSection = live.minSection();
        this.maxSection = live.maxSection();
        int r = Math.max(0, Math.min(radiusChunks, settings.maxRadius));
        int size = live.sectionSize();
        pending.addAll(ringOrder(Math.floorDiv(playerPos.x, size), Math.floorDiv(playerPos.z, size), r));
        totalChunks = pending.size();
    }

    /** Chunks within a square radius, ring 0 first, each ring clockwise from north (V1.0 §1.2). */
    public static List<int[]> ringOrder(int pcx, int pcz, int radius) {
        List<int[]> out = new ArrayList<>();
        for (int ring = 0; ring <= radius; ring++) {
            List<int[]> cells = new ArrayList<>();
            for (int dz = -ring; dz <= ring; dz++) {
                for (int dx = -ring; dx <= ring; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                    cells.add(new int[] {dx, dz});
                }
            }
            cells.sort((a, b) -> {
                int ha = Compass.heading(a[0], a[1]), hb = Compass.heading(b[0], b[1]);
                if (ha != hb) return Integer.compare(ha, hb);
                return Integer.compare(a[0] * a[0] + a[1] * a[1], b[0] * b[0] + b[1] * b[1]);
            });
            for (int[] c : cells) out.add(new int[] {pcx + c[0], pcz + c[1]});
        }
        return out;
    }

    public String player() {
        return player;
    }

    /** The finished report (complete once {@link #step} returned DONE). */
    public ChangeReport report() {
        return report;
    }

    /** The most generator requests ever in flight at once (for tests). */
    public int peakInFlight() {
        return peakInFlight;
    }

    /** Stops the job and releases every ticket. */
    public void cancel() {
        cancelled = true;
        for (Slot s : inFlight) generator.release(s.ticket);
        inFlight.clear();
        for (FbSlot s : fallbackInFlight) fallback.release(s.ticket);
        fallbackInFlight.clear();
        for (Work w : ready) release(w);
        ready.clear();
        if (current != null) release(current);
        current = null;
        phase = Phase.DONE;
    }

    @Override
    public Status step(Slice slice) {
        if (cancelled) return Status.DONE;
        if (phase == Phase.INIT) init();
        if (phase == Phase.COLLECT) {
            long t = slice.microsLeft();
            if (computingFor != null) {
                slice.result(); // rethrows what the computation threw
                Work w = computingFor;
                computingFor = null;
                finishLayers(w, w.batchEnd);
                t = note(0, t, slice);
            }
            pollTickets();
            t = note(1, t, slice);
            fill();
            note(2, t, slice);
            Status out = collect(slice);
            if (out != null) return out;
            slice.progress(chunksDone, totalChunks);
            if (current == null && ready.isEmpty() && inFlight.isEmpty() && fallbackInFlight.isEmpty() && pending.isEmpty()) {
                phase = Phase.CLUSTER;
                clusterer = new Clusterer(changes, live.blocks(), live.fluids(), settings.clusterGrain);
            } else {
                return Status.CONTINUE;
            }
        }
        if (phase == Phase.CLUSTER) {
            long t = slice.microsLeft();
            boolean clustered = clusterer.step(slice);
            note(5, t, slice);
            if (!clustered) return Status.CONTINUE;
            phase = Phase.DESCRIBE;
            describeView = new WorldView(live);
        }
        if (phase == Phase.DESCRIBE) {
            List<Cluster> cs = clusterer.clusters();
            ChangeDescriber words = new ChangeDescriber(lang, live.blocks(), live.fluids());
            int size = live.sectionSize();
            int playerBand = Math.floorDiv(playerPos.y, size);
            while (describeNext < cs.size()) {
                if (slice.expired()) return Status.CONTINUE;
                Cluster c = cs.get(describeNext++);
                ShapeClassifier.classify(c, describeView);
                describeView.clear();
                int band = Math.floorDiv(c.centroid.y, size) - playerBand;
                report.clusters.add(c);
                report.lines.add(new ChangeReport.Line(c, words.describe(c, playerPos), band, playerPos.distance(c.centroid)));
            }
            sortLines();
            if (report.lines.isEmpty() && report.notices.isEmpty()) report.notice(lang.get("dnc.nothing"));
            phase = Phase.DONE;
        }
        return Status.DONE;
    }

    private void init() {
        String recorded = generator.recordedVersion(), now = generator.currentVersion();
        if (recorded != null && now != null && !recorded.equals(now)) {
            if (generator.canGenerateWith(recorded)) {
                version = recorded;
            } else {
                obscured = true;
                report.notice(lang.get("dnc.obscured"));
                if (fallback == null) {
                    report.worldObscured = true;
                    for (int[] c : pending) finish(c[0], c[1], ChangeReport.ChunkStatus.OBSCURED, null);
                    pending.clear();
                }
            }
        }
        phase = Phase.COLLECT;
    }

    /** Starts requests (or fetches fallback snapshots) up to the in-flight limit. */
    private void fill() {
        while (!pending.isEmpty() && inFlight.size() + fallbackInFlight.size() < settings.maxInFlight
            && ready.size() < settings.maxInFlight) {
            int[] c = pending.remove(0);
            int cx = c[0], cz = c[1];
            if (!live.isLoaded(cx, cz)) {
                finish(cx, cz, ChangeReport.ChunkStatus.NOT_LOADED, null);
                report.notice(lang.get("dnc.notLoaded"));
                continue;
            }
            if (obscured) {
                askFallback(cx, cz, ChangeReport.ChunkStatus.OBSCURED);
                continue;
            }
            int t = generator.request(cx, cz, version);
            if (t < 0) {
                generatorFailed(cx, cz);
            } else {
                inFlight.add(new Slot(cx, cz, t));
                peakInFlight = Math.max(peakInFlight, inFlight.size());
            }
        }
    }

    private void pollTickets() {
        pollFallbacks();
        for (int i = 0; i < inFlight.size(); i++) {
            Slot s = inFlight.get(i);
            BaselineColumn col = generator.poll(s.ticket);
            if (col.status == BaselineColumn.Status.PENDING) {
                if (++s.waited <= settings.maxPendingSteps) continue;
                col = BaselineColumn.failed(s.cx, s.cz, "timeout");
            }
            inFlight.remove(i--);
            if (col.status == BaselineColumn.Status.READY) {
                ready.add(new Work(col, BaselineColumn.From.GENERATOR, s.ticket));
            } else {
                generator.release(s.ticket);
                generatorFailed(s.cx, s.cz);
            }
        }
    }

    private void generatorFailed(int cx, int cz) {
        askFallback(cx, cz, ChangeReport.ChunkStatus.CANT_TELL);
    }

    /** Asks WorldBackup for the chunk; if it has none, the chunk ends with {@code onNone}. */
    private void askFallback(int cx, int cz, ChangeReport.ChunkStatus onNone) {
        int t = fallback == null ? -1 : fallback.request(cx, cz);
        if (t < 0) {
            noFallback(cx, cz, onNone);
        } else {
            fallbackInFlight.add(new FbSlot(cx, cz, t, onNone));
        }
    }

    private void noFallback(int cx, int cz, ChangeReport.ChunkStatus onNone) {
        finish(cx, cz, onNone, null);
        if (onNone == ChangeReport.ChunkStatus.CANT_TELL) report.notice(lang.get("dnc.cantTell"));
        else if (onNone == ChangeReport.ChunkStatus.BASELINE_CHANGED) report.notice(lang.get("dnc.obscured"));
    }

    private void pollFallbacks() {
        for (int i = 0; i < fallbackInFlight.size(); i++) {
            FbSlot s = fallbackInFlight.get(i);
            BaselineColumn col = fallback.poll(s.ticket);
            if (col.status == BaselineColumn.Status.PENDING) {
                if (++s.waited <= settings.maxPendingSteps) continue;
                col = BaselineColumn.failed(s.cx, s.cz, "timeout");
            }
            fallbackInFlight.remove(i--);
            fallback.release(s.ticket);
            if (col.status == BaselineColumn.Status.READY) {
                ready.add(new Work(col, BaselineColumn.From.FALLBACK, -1));
            } else {
                noFallback(s.cx, s.cz, s.onNone);
            }
        }
    }

    /**
     * The chunks' sections, layer by layer: the trust check over every layer first, then the diff (V1.0 §6.1-6.2).
     * Each layer's sections are prefetched into the chunk's view here, on the world thread, one read at a time; the
     * check or diff over them then runs on a worker ({@link Status#COMPUTE}, a couple of layers at once) or inline
     * when the slice has room. The computation touches only sections already in the view. Returns COMPUTE when work
     * was handed over, otherwise null (the caller reports progress and continues).
     */
    private Status collect(Slice slice) {
        boolean workers = slice.workersAvailable();
        boolean didWork = false;
        while (true) {
            if (current == null) {
                if (ready.isEmpty()) {
                    fill();
                    if (ready.isEmpty()) return null;
                }
                if (slice.expired()) return null;
                current = ready.remove(0);
                // One view for the whole job, cleared between chunks, reusing its section buffers.
                if (jobView == null) {
                    jobView = new WorldView(live);
                    jobView.reuseBuffers(true);
                }
                jobView.clear();
                current.view = jobView;
                current.sy = minSection;
                current.prepared = minSection;
            }
            Work w = current;
            if (w.sy > maxSection) {
                long t = slice.microsLeft();
                endOfPass(w);
                note(4, t, slice);
                continue;
            }
            if (w.prepared < w.sy) w.prepared = w.sy;
            int layers = w.prepared - w.sy;
            if (w.prepared <= maxSection && layers < (workers ? MAX_LAYERS : 1)) {
                if (slice.expired() || slice.microsLeft() < READ_MICROS || (didWork && !readCost.fits(slice))) return null;
                long t = slice.microsLeft();
                int r = prefetch(w, w.prepared);
                note(3, t, slice);
                if (r > 0) readCost.measure(t, slice);
                if (r < 0) {
                    // Unloaded since the job started: nothing more to compare here.
                    release(w);
                    finish(w.cx, w.cz, ChangeReport.ChunkStatus.NOT_LOADED, null);
                    report.notice(lang.get("dnc.notLoaded"));
                    w.view.clear();
                    current = null;
                    continue;
                }
                if (r == 0) w.prepared++;
                didWork = true;
                continue;
            }
            if (workers) {
                // The place on a worker is reserved in the step that hands the work over (CD-105).
                if (!slice.workerRoom()) return null;
                computingFor = w;
                w.batchEnd = w.prepared;
                slice.progress(chunksDone, totalChunks);
                return Status.COMPUTE;
            }
            if (didWork && slice.microsLeft() < grainMicros) return null;
            long before = slice.microsLeft();
            computeLayers(w, w.sy, w.prepared);
            finishLayers(w, w.prepared);
            measure(before, slice.microsLeft());
            didWork = true;
        }
    }

    @Override
    public java.util.function.Supplier<Object> computation() {
        final Work w = computingFor;
        if (w == null) return null;
        final int from = w.sy, to = w.batchEnd;
        return () -> {
            computeLayers(w, from, to);
            return Boolean.TRUE;
        };
    }

    /**
     * Reads into the chunk's view what layer {@code sy}'s computation will touch: the section itself, and for the
     * trust check its 26 neighbours (the deep check reaches 8 blocks). Returns 1 after one read (call again), 0 when
     * the layer is ready, -1 when the chunk's own section is gone.
     */
    private int prefetch(Work w, int sy) {
        boolean had = w.view.has(w.cx, sy, w.cz);
        if (w.view.section(w.cx, sy, w.cz) == null) return -1;
        if (!had) return 1;
        if (!w.trusting || w.from != BaselineColumn.From.GENERATOR) return 0;
        for (int dy = -1; dy <= 1; dy++) {
            int nsy = sy + dy;
            if (nsy < minSection || nsy > maxSection) continue;
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (w.view.has(w.cx + dx, nsy, w.cz + dz)) continue;
                    w.view.section(w.cx + dx, nsy, w.cz + dz);
                    return 1;
                }
            }
        }
        return 0;
    }

    /** The check or diff over prefetched layers [from, to): pure, on the copies in the view. */
    private void computeLayers(Work w, int from, int to) {
        for (int sy = from; sy < to; sy++) {
            SectionData sec = w.view.section(w.cx, sy, w.cz);
            SectionData base = w.base.section(sy);
            if (w.trusting) {
                if (w.from == BaselineColumn.From.GENERATOR) DeepCheck.tally(w.view, sec, base, settings.deepReach, w.tally);
            } else {
                Differ.diff(sec, base, blocks, settings, changes);
            }
        }
    }

    /** After layers [w.sy, to) are computed: keep only the sections the next layers can still need. */
    private void finishLayers(Work w, int to) {
        for (int sy = w.sy; sy < to; sy++) {
            if (sy - 1 >= minSection) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) w.view.forget(w.cx + dx, sy - 1, w.cz + dz);
                }
            }
        }
        w.sy = to;
    }

    /** The end of a pass over a chunk: after the trust check, decide; after the diff, the chunk is done. */
    private void endOfPass(Work w) {
        if (w.trusting) {
            w.trusting = false;
            w.sy = minSection;
            w.prepared = minSection;
            if (w.from == BaselineColumn.From.GENERATOR && w.tally.changed(settings.trustPercent, settings.trustMinSample)) {
                release(w);
                w.view.clear();
                current = null;
                askFallback(w.cx, w.cz, ChangeReport.ChunkStatus.BASELINE_CHANGED);
                return;
            }
            w.view.clear();
            return;
        }
        release(w);
        finish(w.cx, w.cz, ChangeReport.ChunkStatus.COMPARED, w.from);
        w.view.clear();
        current = null;
    }

    /** The longest time each part of a step took, in microseconds from the slice: diagnostics for {@link #timings}. */
    private final long[] partMax = new long[6];
    private static final String[] PARTS = {"apply", "poll", "fill", "read", "passEnd", "cluster"};

    /** Records a part's time (from {@code before}, the slice's microseconds left when it began); returns now's. */
    private long note(int part, long before, Slice slice) {
        long now = slice.microsLeft();
        if (before == Long.MAX_VALUE || now == Long.MAX_VALUE) return now;
        long used = before - now;
        if (used > partMax[part]) partMax[part] = used;
        return now;
    }

    /** The longest time each part of a step took, for diagnostics ("read 612us, fill 40us, ..."). */
    public String timings() {
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < PARTS.length; k++) {
            if (k > 0) b.append(", ");
            b.append(PARTS[k]).append(' ').append(partMax[k]).append("us");
        }
        return b.toString();
    }

    /** Folds one inline grain's measured time into the estimate. */
    private void measure(long before, long after) {
        if (before == Long.MAX_VALUE || after == Long.MAX_VALUE) return;
        long used = before - after;
        // A slow grain counts at once (an overrun is a dear way to learn); faster ones average in.
        if (used > grainMicros) grainMicros = Math.max(grainMicros, Math.min(halsmapper.core.work.Cost.CAP, used));
        else if (used > 0) grainMicros = (grainMicros * 3 + used) / 4;
    }

    /** Drops the baseline's data and frees its ticket (once). */
    private void release(Work w) {
        if (w.ticket >= 0) generator.release(w.ticket);
        w.ticket = -1;
        w.base = BaselineColumn.ready(w.cx, w.cz);
    }

    private void finish(int cx, int cz, ChangeReport.ChunkStatus status, BaselineColumn.From from) {
        report.chunks.add(new ChangeReport.ChunkResult(cx, cz, status, from));
        chunksDone++;
    }

    private void sortLines() {
        Collections.sort(report.lines, (a, b) -> {
            if (a.distance != b.distance) return Integer.compare(a.distance, b.distance);
            if (a.band != b.band) return Integer.compare(Math.abs(a.band), Math.abs(b.band));
            return a.cluster.centroid.compareTo(b.cluster.centroid);
        });
    }
}
