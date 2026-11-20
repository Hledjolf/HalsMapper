package halsmapper.core.find;

import halsmapper.core.inventory.ChunkRecord;
import halsmapper.core.inventory.Inventory;
import halsmapper.core.inventory.SectionSummary;
import halsmapper.core.lang.Lang;
import halsmapper.core.scan.Clock;
import halsmapper.core.scan.ScanJob;
import halsmapper.core.scan.ScanRequest;
import halsmapper.core.work.Cost;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;

import java.util.List;

/**
 * A finder query as one resumable job: a {@link ScanJob} over the query's area feeding a {@link Finder}, plus
 * the finder's own grains (the StoneFinder's positional pass). Read {@link #rows()} at any time; they grow as
 * the scan proceeds. The MobFinder isn't a job (it's live); see {@link MobFinder}.
 */
public final class FinderJob implements Stepper {
    private final Finder finder;
    private final ScanJob scan;
    private boolean scanDone;

    /**
     * @param hook optional: called before the finder for each section and chunk, so the adapter can refresh a
     *             chunk's spawners and prefab hits when the scan first touches it. May be null.
     */
    public FinderJob(FinderQuery q, Finder finder, ChunkSource src, Inventory inv, Clock clock, ScanJob.Listener hook) {
        this.finder = finder;
        ScanRequest req = new ScanRequest(q.centre).radius(q.radiusChunks).bands(q.bandsUp, q.bandsDown);
        req.exposure = true;
        req.waitForUnloaded = q.waitForUnloaded;
        this.scan = new ScanJob(req, src, inv, clock, new ScanJob.Listener() {
            @Override
            public void section(SectionSummary s, int bandRank) {
                if (hook != null) hook.section(s, bandRank);
                finder.section(s, bandRank);
            }

            @Override
            public void chunk(ChunkRecord record) {
                if (hook != null) hook.chunk(record);
                finder.chunk(record);
            }
        });
    }

    /** The finder for a query kind; null for MOB (live: {@link MobFinder}) and PREFAB (the prefab package's). */
    public static Finder finderFor(FinderQuery q, ChunkSource src, Lang lang) {
        switch (q.kind) {
            case ORE: return new OreFinder(q, src.blocks(), lang, src.sectionSize());
            case STONE: return new StoneFinder(q, src, lang);
            case FLUID: return new FluidFinder(q, lang, src.sectionSize());
            case SPAWNER: return new SpawnerFinder(q, lang, src.sectionSize());
            default: return null;
        }
    }

    @Override
    public Status step(Slice slice) {
        boolean didWork = false;
        while (finder.hasWork() && roomFor(slice, didWork)) {
            work(slice);
            didWork = true;
        }
        if (!scanDone) {
            Status st = scan.step(slice);
            if (st == Status.FAILED) return Status.FAILED;
            // The scan hands its summaries to a worker (V1.1 §2.9.3); pass that through to the runner.
            if (st == Status.COMPUTE) {
                slice.progress(scan.done(), scan.total());
                return Status.COMPUTE;
            }
            scanDone = st == Status.DONE;
        }
        // Once the scan is done, the finder's own grains are all that's left: one per step at least, so a small slice
        // can't stall it.
        if (scanDone && finder.hasWork() && !slice.expired() && !didWork) {
            work(slice);
            didWork = true;
        }
        while (finder.hasWork() && roomFor(slice, true)) work(slice);
        slice.progress(scan.done(), scan.total());
        if (!scanDone || finder.hasWork()) return Status.CONTINUE;
        return finish(slice);
    }

    /** The rows, made once the scan and the finder are done; null until then. */
    private List<FinderRow> finalRows;
    /** The rows' computation, handed to a worker; null when none is out. */
    private java.util.function.Supplier<Object> rowsComp;
    private boolean rowsOut;

    /**
     * The last step: the rows (grouping every hit into veins and pools, thousands of cells on a big search) are
     * made once, on a worker when there is one, never under the lock on the world's thread when it's read
     * (self-test 2026-11-11: 136 ms there, holding up the survey).
     */
    @SuppressWarnings("unchecked")
    private Status finish(Slice slice) {
        if (finalRows != null) return Status.DONE;
        if (rowsOut) {
            rowsOut = false;
            Object r = slice.result();
            if (r instanceof List) {
                finalRows = (List<FinderRow>) r;
                return Status.DONE;
            }
        }
        if (slice.workersAvailable()) {
            if (!slice.workerRoom()) return Status.CONTINUE;
            rowsComp = () -> finder.rows();
            rowsOut = true;
            return Status.COMPUTE;
        }
        finalRows = finder.rows();
        return Status.DONE;
    }

    @Override
    public java.util.function.Supplier<Object> computation() {
        if (rowsComp != null) {
            java.util.function.Supplier<Object> c = rowsComp;
            rowsComp = null;
            return c;
        }
        return scan.computation();
    }

    /** A finder grain (one section's positional pass) takes up to about this long, in microseconds: the least estimate. */
    static final long WORK_MICROS = 1000;
    /** A finder grain, measured. */
    private final Cost workCost = new Cost(WORK_MICROS);

    private void work(Slice slice) {
        long t = Cost.mark(slice);
        finder.work();
        workCost.measure(t, slice);
    }

    /**
     * Room for one more finder grain: the slice isn't over and has at least {@link #WORK_MICROS} left, and, once a
     * grain has run in this step, at least the grain's measured time.
     */
    private boolean roomFor(Slice slice, boolean didWork) {
        if (slice.expired() || slice.microsLeft() < WORK_MICROS) return false;
        return !didWork || workCost.fits(slice);
    }

    /** The rows: final once the job is done (made once); before that, made now from what's found so far. */
    public List<FinderRow> rows() {
        List<FinderRow> f = finalRows;
        return f != null ? f : finder.rows();
    }

    public ScanJob scan() {
        return scan;
    }
}
