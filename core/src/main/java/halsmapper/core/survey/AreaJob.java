package halsmapper.core.survey;

import halsmapper.core.network.Network;
import halsmapper.core.network.Stitcher;
import halsmapper.core.network.SurveyRecord;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The network over an area of chunks, from the survey (V1.1 §2.9): the stitched graph from the cache when no
 * record in the area has changed; otherwise the area's missing or stale chunks are surveyed first (a cold search
 * jumps the queue, §2.9.3), then the records are stitched, on a worker when there is one. Searches, routes and
 * hunts build on this instead of analyzing terrain themselves.
 *
 * <p>Progress is in chunks surveyed, plus one for the stitch.
 */
public final class AreaJob implements halsmapper.core.work.LockedInParts {
    private final Survey sv;
    private final int cx0, cz0, cx1, cz1;
    private SurveyJob cold;
    private int coldTotal = -1;
    private final SurveyJob.NoWorkers noWorkers;
    private int phase;
    private long signature;
    private Stitcher sliced;
    private Supplier<Object> comp;
    private Supplier<Object> innerComp;
    private Network network;
    private boolean fromCache;
    private String failure;

    public AreaJob(Survey sv, int cx0, int cz0, int cx1, int cz1, SurveyJob.NoWorkers noWorkers) {
        this.sv = sv;
        this.cx0 = Math.min(cx0, cx1);
        this.cz0 = Math.min(cz0, cz1);
        this.cx1 = Math.max(cx0, cx1);
        this.cz1 = Math.max(cz0, cz1);
        this.noWorkers = noWorkers;
    }

    /**
     * Which chunks need surveying, decided on the first step (or first ask): it reads the world (what's loaded), so
     * it must happen on the world's thread, not where the job was made.
     */
    private void plan() {
        if (cold != null) return;
        List<int[]> todo = new ArrayList<>();
        for (int cz = cz0; cz <= cz1; cz++)
            for (int cx = cx0; cx <= cx1; cx++) {
                if (sv.need(cx, cz) != Survey.Need.NONE) todo.add(new int[] {cx, cz});
            }
        coldTotal = todo.size();
        cold = SurveyJob.chunks(sv, todo, noWorkers);
    }

    /** The chunks around a block position within a radius in blocks. */
    public static AreaJob around(Survey sv, int x, int z, int radius, SurveyJob.NoWorkers noWorkers) {
        int s = sv.size();
        return new AreaJob(sv, Math.floorDiv(x - radius, s), Math.floorDiv(z - radius, s),
            Math.floorDiv(x + radius, s), Math.floorDiv(z + radius, s), noWorkers);
    }

    /** Where the job is, for measuring tests. */
    public String state() {
        return "phase " + phase + (phase == 0 && cold != null ? " " + cold.state() : phase == 2 ? " " + sliced.state() : "");
    }

    /** Diagnostics: the cold survey's part timings ({@link SurveyJob#timings}). */
    public String timings() {
        return cold == null ? "" : cold.timings();
    }

    public Network network() {
        return network;
    }

    /** True when the graph came from the cache without any work. */
    public boolean fromCache() {
        return fromCache;
    }

    /** Chunks that needed surveying when the job started (call on the world's thread, or after it ran). */
    public int coldChunks() {
        plan();
        return coldTotal;
    }

    @Override
    public String failure() {
        return failure;
    }

    @Override
    public Supplier<Object> computation() {
        Supplier<Object> c = innerComp != null ? innerComp : comp;
        innerComp = null;
        comp = null;
        return c;
    }

    /** The area's regions are in memory (or were, and their records are held here). */
    private boolean areaLoaded;
    private long[] loading;
    /**
     * The area's records as its regions were read: a region dropped over the store's cap before the stitch is
     * then not read again (an area wider than the cap would never finish).
     */
    private final java.util.Map<Long, SurveyRecord> held = new java.util.HashMap<>();

    /**
     * Reads the area's regions the store doesn't hold (V1.1 §2.9: build records are read lazily): one per step, on
     * a worker when there is one. Null when every region is in.
     */
    private Status loadArea(Slice slice) {
        if (loading != null) {
            long[] l = loading;
            loading = null;
            Object r = slice.result();
            if (r instanceof SurveyStore.Loaded) sv.store.install((SurveyStore.Loaded) r);
            hold((int) l[0], (int) l[1]);
        }
        int r0x = Math.floorDiv(cx0, SurveyStore.REGION), r1x = Math.floorDiv(cx1, SurveyStore.REGION);
        int r0z = Math.floorDiv(cz0, SurveyStore.REGION), r1z = Math.floorDiv(cz1, SurveyStore.REGION);
        for (int rz = r0z; rz <= r1z; rz++)
            for (int rx = r0x; rx <= r1x; rx++) {
                long rk = (((long) rx) << 32) ^ (rz & 0xffffffffL);
                if (heldRegions.contains(rk)) continue;
                if (sv.store.ready(rx * SurveyStore.REGION, rz * SurveyStore.REGION)) {
                    hold(rx, rz);
                    continue;
                }
                if (!slice.workersAvailable()) {
                    if (noWorkers != null) noWorkers.noWorkers();
                    sv.store.loadNow(rx, rz);
                    hold(rx, rz);
                    return Status.CONTINUE;
                }
                if (!slice.workerRoom()) return Status.CONTINUE;
                final SurveyStore.Files f = sv.store.files();
                final int x = rx, z = rz;
                comp = () -> SurveyStore.read(f, x, z);
                loading = new long[] {rx, rz};
                return Status.COMPUTE;
            }
        return null;
    }

    private final java.util.Set<Long> heldRegions = new java.util.HashSet<>();

    private void hold(int rx, int rz) {
        heldRegions.add((((long) rx) << 32) ^ (rz & 0xffffffffL));
        for (int cz = Math.max(cz0, rz * SurveyStore.REGION); cz <= Math.min(cz1, rz * SurveyStore.REGION + SurveyStore.REGION - 1); cz++)
            for (int cx = Math.max(cx0, rx * SurveyStore.REGION); cx <= Math.min(cx1, rx * SurveyStore.REGION + SurveyStore.REGION - 1); cx++) {
                SurveyRecord r = sv.store.peek(cx, cz);
                if (r != null) held.put(SurveyStore.key(cx, cz), r);
            }
    }

    /** The chunk's newest record: the store's, or, its region dropped since, the one held from the read. */
    private SurveyRecord record(int cx, int cz) {
        SurveyRecord r = sv.store.peek(cx, cz);
        if (r != null || sv.store.ready(cx, cz)) return r;
        return held.get(SurveyStore.key(cx, cz));
    }

    @Override
    public Status step(Slice slice) {
        return step(slice, HELD);
    }

    /** Under the lock but for what its survey does without it (reading the world). */
    @Override
    public Status step(Slice slice, Guard lock) {
        while (true) {
            Status s = lock.under(() -> guarded(slice));
            if (s != null) return s;
            Status c = cold.step(slice, lock);
            s = lock.under(() -> surveyed(slice, c));
            if (s != null) return s;
        }
    }

    /** After a step of the survey: what this step says, or null when every chunk is surveyed. */
    private Status surveyed(Slice slice, Status s) {
        slice.progress(cold.chunksDone(), coldTotal + 1L);
        if (s == Status.COMPUTE) {
            innerComp = cold.computation();
            return Status.COMPUTE;
        }
        if (s == Status.FAILED) {
            failure = cold.failure();
            return Status.FAILED;
        }
        if (s != Status.DONE) return Status.CONTINUE;
        phase = 1;
        return null;
    }

    /** A step's own work: its status, or null when the survey is to go on. */
    private Status guarded(Slice slice) {
        if (!areaLoaded) {
            Status ls = loadArea(slice);
            if (ls != null) return ls;
            areaLoaded = true;
        }
        plan();
        while (true) {
            switch (phase) {
                case 0: {
                    if (coldTotal == 0) {
                        Network cached = sv.store.stitched(cx0, cz0, cx1, cz1);
                        if (cached != null) {
                            network = cached;
                            fromCache = true;
                            slice.progress(1, 1);
                            return Status.DONE;
                        }
                    }
                    return null;
                }
                case 1: {
                    Network cached = sv.store.stitched(cx0, cz0, cx1, cz1);
                    if (cached != null) {
                        network = cached;
                        return Status.DONE;
                    }
                    List<SurveyRecord> recs = new ArrayList<>();
                    for (int cz = cz0; cz <= cz1; cz++)
                        for (int cx = cx0; cx <= cx1; cx++) {
                            SurveyRecord r = record(cx, cz);
                            if (r != null) recs.add(r);
                        }
                    signature = sv.store.signature(cx0, cz0, cx1, cz1);
                    if (!slice.workersAvailable()) {
                        if (noWorkers != null) noWorkers.noWorkers();
                        sliced = new Stitcher(recs, sv.live.blocks(), sv.params, sv.world);
                        phase = 2;
                        break;
                    }
                    if (!slice.workerRoom()) return Status.CONTINUE;
                    final List<SurveyRecord> copy = recs;
                    comp = () -> Stitcher.stitch(copy, sv.live.blocks(), sv.params, sv.world);
                    phase = 3;
                    return Status.COMPUTE;
                }
                case 2: {
                    if (sliced.step(slice) != Status.DONE) return Status.CONTINUE;
                    finish(sliced.network());
                    return Status.DONE;
                }
                default: {
                    Object r = slice.result();
                    if (!(r instanceof Network)) {
                        failure = "stitching gave no network";
                        return Status.FAILED;
                    }
                    finish((Network) r);
                    return Status.DONE;
                }
            }
        }
    }

    private void finish(Network n) {
        network = n;
        sv.store.putStitched(cx0, cz0, cx1, cz1, signature, n);
    }
}
