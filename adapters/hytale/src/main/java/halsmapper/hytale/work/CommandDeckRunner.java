package halsmapper.hytale.work;

import halsmapper.core.work.Stepper;
import hledjolf.work.api.Job;
import hledjolf.work.api.JobSpec;
import hledjolf.work.api.JobState;
import hledjolf.work.api.Step;
import hledjolf.work.api.Submitted;
import hledjolf.work.api.Work;

import java.util.function.Consumer;

/**
 * Jobs on CommandDeck's work slicer ({@code commanddeck.work}, CommandDeck 1.3). This is the only class that names
 * {@code hledjolf.work.api}; it's touched only after {@link WorkApi#present()} says the API is on the class path, so
 * an older CommandDeck never causes a class-loading error.
 */
public final class CommandDeckRunner implements WorkRunner {
    /** True when the slicer is installed now (CommandDeck installs it in its setup). Call only when {@link WorkApi#present()}. */
    public static boolean installed() {
        return Work.lookup() != null;
    }

    static hledjolf.work.api.Priority map(Priority p) {
        switch (p) {
            case INTERACTIVE: return hledjolf.work.api.Priority.INTERACTIVE;
            case BACKGROUND: return hledjolf.work.api.Priority.BACKGROUND;
            default: return hledjolf.work.api.Priority.NORMAL;
        }
    }

    /** The core's slice over the slicer's. */
    static final class SliceView implements halsmapper.core.work.Slice {
        private final hledjolf.work.api.Slice slice;

        SliceView(hledjolf.work.api.Slice slice) {
            this.slice = slice;
        }

        @Override
        public boolean expired() {
            return slice.expired();
        }

        @Override
        public void progress(long done, long total) {
            slice.progress(done, total);
        }

        @Override
        public long microsLeft() {
            return slice.microsLeft();
        }

        @Override
        public boolean workersAvailable() {
            return slice.workersAvailable();
        }

        @Override
        public boolean workerRoom() {
            return slice.workerRoom();
        }

        @Override
        public Object result() {
            return slice.result();
        }
    }

    /** A step at least this long is reported with its job's part timings (strict mode allows 4 ms). */
    static final long SLOW_STEP_MS = 20;

    /** Where slow-step reports go (the plugin's warning log); none until set. */
    public static volatile Consumer<String> slowLog;

    private static volatile long lastSlowReport;

    /** Milliseconds every garbage collector has spent so far, to tell a pause from our own work. */
    static long gcMillis() {
        long t = 0;
        for (java.lang.management.GarbageCollectorMXBean b : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            long x = b.getCollectionTime();
            if (x > 0) t += x;
        }
        return t;
    }

    /** At most one report every 10 s, so a bad patch can't flood the log. */
    static void reportSlow(Stepper s, Stepper.Status st, long ms, long gcMs) {
        Consumer<String> log = slowLog;
        long now = System.currentTimeMillis();
        if (log == null || now - lastSlowReport < 10_000) return;
        lastSlowReport = now;
        String parts = "";
        long waitMs = -1;
        if (s instanceof halsmapper.hytale.Mapper.Locked) {
            halsmapper.hytale.Mapper.Locked l = (halsmapper.hytale.Mapper.Locked) s;
            waitMs = l.lastWaitNanos / 1_000_000;
            s = l.inner;
        }
        if (s instanceof halsmapper.core.survey.SurveyJob) {
            halsmapper.core.survey.SurveyJob j = (halsmapper.core.survey.SurveyJob) s;
            parts = "; longest parts so far: " + j.timings() + "; " + j.state();
        }
        log.accept("slow step: " + s.getClass().getSimpleName() + " took " + ms + " ms (" + st + "), garbage collection "
            + gcMs + " ms during it" + (waitMs < 0 ? "" : ", waiting for Hal's Mapper's lock " + waitMs + " ms") + parts
            + LockWatch.lastReport());
    }

    /**
     * A core stepper as a work job: CONTINUE stays CONTINUE, DONE finishes with no result, FAILED with its reason,
     * COMPUTE hands the stepper's computation to CommandDeck's worker threads ({@code Step.compute}, CD-105).
     */
    static Job job(Stepper s) {
        return slice -> {
            long gc0 = gcMillis(), t0 = System.nanoTime();
            Stepper.Status st = s.step(new SliceView(slice));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (ms >= SLOW_STEP_MS) reportSlow(s, st, ms, gcMillis() - gc0);
            switch (st) {
                case DONE: return Step.done(null);
                case FAILED: {
                    String why = s.failure();
                    return Step.failed(why == null ? "failed" : why);
                }
                case COMPUTE: {
                    java.util.function.Supplier<Object> work = s.computation();
                    if (work == null) return Step.failed("compute without a computation");
                    return Step.compute(work::get);
                }
                default: return Step.CONTINUE;
            }
        };
    }

    @Override
    public String submit(String name, Priority priority, String world, String player, Stepper stepper, Consumer<Stepper.Status> done) {
        Work work = Work.lookup();
        if (work == null) return "CommandDeck's work slicer isn't running.";
        Submitted s = work.submit(new JobSpec(OWNER, name, map(priority), world, player), job(stepper));
        if (!s.ok()) return s.message() != null ? s.message() : s.refusal();
        s.handle().onFinish(o -> {
            if (o.state() == JobState.DONE) {
                done.accept(Stepper.Status.DONE);
            } else if (o.state() == JobState.FAILED) {
                done.accept(Stepper.Status.FAILED);
            } else {
                done.accept(null);
            }
        });
        return null;
    }

    @Override
    public String describe() {
        Work w = Work.lookup();
        if (w == null) return "CommandDeck's work slicer isn't running.";
        int mine = 0;
        for (hledjolf.work.api.JobInfo j : w.jobs()) {
            if (OWNER.equals(j.owner())) mine++;
        }
        return "CommandDeck work slicer " + w.apiVersion() + ", " + mine + " Hal's Mapper job" + (mine == 1 ? "" : "s") + " waiting or running.";
    }
}
