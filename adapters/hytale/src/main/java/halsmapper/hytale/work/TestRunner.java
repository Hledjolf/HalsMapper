package halsmapper.hytale.work;

import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Test-only: steps each job once per tick, for at most {@link #BUDGET_NANOS} of time a step, on its world's thread. Used only when CommandDeck's
 * slicer is missing and {@code -Dhalsmapper.testScheduler=1} is set (design V1.0 §1.4 allows it in tests only).
 * Not a scheduler: no budget, no fairness, no priorities.
 */
public final class TestRunner implements WorkRunner {
    /** How the runner reaches a world's thread; the plugin gives {@code World.execute}. Null when the world is gone. */
    public interface Worlds {
        /** Runs {@code r} on the named world's thread (null world: any world). False when there's no such world. */
        boolean onWorldThread(String world, Runnable r);
    }

    /**
     * A step's time: like CommandDeck's slicer, the slice expires by the clock, not by a grain count. 4 ms, CommandDeck's
     * default budget; {@code -Dhalsmapper.testBudgetMs} changes it for test runs.
     */
    static final long BUDGET_NANOS = Long.getLong("halsmapper.testBudgetMs", 4L) * 1_000_000L;

    /**
     * Worker threads for computations (V1.1 §2.9.3), as CommandDeck's {@code WorkWorkerThreads}: 1 by default,
     * {@code -Dhalsmapper.testWorkers=0} for the sliced path. Test runs only.
     */
    static final int WORKERS = Integer.getInteger("halsmapper.testWorkers", 1);
    private static final int QUEUE = 8;
    private final java.util.concurrent.ExecutorService workers = WORKERS <= 0 ? null
        : java.util.concurrent.Executors.newFixedThreadPool(WORKERS, r -> {
            Thread t = new Thread(r, "HalsMapper test worker");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
    private int computing;

    private static final class Entry {
        final Stepper job;
        final Consumer<Stepper.Status> done;
        boolean running;
        /** The last computation's value (or what it threw), for the next step. */
        Object result;
        Throwable thrown;

        Entry(Stepper job, Consumer<Stepper.Status> done) {
            this.job = job;
            this.done = done;
        }
    }

    private final Worlds worlds;
    private final Map<String, List<Entry>> byWorld = new LinkedHashMap<>();

    public TestRunner(Worlds worlds) {
        this.worlds = worlds;
    }

    @Override
    public synchronized String submit(String name, Priority priority, String world, String player, Stepper job, Consumer<Stepper.Status> done) {
        byWorld.computeIfAbsent(world == null ? "" : world, k -> new ArrayList<>()).add(new Entry(job, done));
        return null;
    }

    /** Called once per tick by the plugin's ticker. */
    public void tick() {
        List<Map.Entry<String, List<Entry>>> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>();
            for (Map.Entry<String, List<Entry>> e : byWorld.entrySet()) {
                snapshot.add(Map.entry(e.getKey(), new ArrayList<>(e.getValue())));
            }
        }
        for (Map.Entry<String, List<Entry>> e : snapshot) {
            String world = e.getKey().isEmpty() ? null : e.getKey();
            for (Entry entry : e.getValue()) {
                synchronized (this) {
                    if (entry.running) continue;
                    entry.running = true;
                }
                boolean queued = worlds.onWorldThread(world, () -> stepOnce(e.getKey(), entry));
                if (!queued) finish(e.getKey(), entry, null);
            }
        }
    }

    private void stepOnce(String world, Entry entry) {
        Stepper.Status st;
        Object carried = entry.result;
        Throwable thrown = entry.thrown;
        entry.result = null;
        entry.thrown = null;
        boolean[] reserved = {false};
        try {
            Slice base = timed(BUDGET_NANOS);
            st = entry.job.step(new Slice() {
                @Override public boolean expired() { return base.expired(); }
                @Override public long microsLeft() { return base.microsLeft(); }
                @Override public void progress(long d, long t) {}
                @Override public boolean workersAvailable() { return workers != null; }

                @Override
                public boolean workerRoom() {
                    synchronized (TestRunner.this) {
                        if (workers == null || computing >= QUEUE) return false;
                        if (!reserved[0]) {
                            reserved[0] = true;
                            computing++;
                        }
                        return true;
                    }
                }

                @Override
                public Object result() {
                    if (thrown instanceof RuntimeException) throw (RuntimeException) thrown;
                    if (thrown instanceof Error) throw (Error) thrown;
                    return carried;
                }
            });
        } catch (Throwable ex) {
            // Anything thrown ends the job as FAILED; an Error left uncaught would leave it "running" for ever.
            st = Stepper.Status.FAILED;
        }
        if (st == Stepper.Status.COMPUTE && reserved[0]) {
            java.util.function.Supplier<Object> work = entry.job.computation();
            if (work != null) {
                workers.execute(() -> {
                    try {
                        entry.result = work.get();
                    } catch (Throwable e) {
                        entry.thrown = e;
                    }
                    synchronized (TestRunner.this) {
                        computing--;
                        entry.running = false;
                    }
                });
                return;
            }
            st = Stepper.Status.FAILED;
        } else if (st == Stepper.Status.COMPUTE) {
            st = Stepper.Status.FAILED; // a computation without a reserved place, as CommandDeck refuses it
        }
        if (reserved[0]) {
            synchronized (this) {
                computing--;
            }
        }
        if (st == Stepper.Status.CONTINUE) {
            synchronized (this) {
                entry.running = false;
            }
        } else {
            finish(world, entry, st);
        }
    }

    private void finish(String world, Entry entry, Stepper.Status st) {
        synchronized (this) {
            List<Entry> l = byWorld.get(world);
            if (l != null) l.remove(entry);
        }
        entry.done.accept(st);
    }

    /** Expires once {@code nanos} have passed since it was made. */
    static Slice timed(long nanos) {
        long end = System.nanoTime() + nanos;
        return new Slice() {
            @Override
            public boolean expired() {
                return System.nanoTime() - end >= 0;
            }

            @Override
            public long microsLeft() {
                return (end - System.nanoTime()) / 1000;
            }

            @Override
            public void progress(long done, long total) {}
        };
    }

    static Slice grains(int n) {
        return new Slice() {
            private int left = n;

            @Override
            public boolean expired() {
                return left-- <= 0;
            }

            @Override
            public void progress(long done, long total) {}
        };
    }

    @Override
    public void shutdown() {
        if (workers != null) workers.shutdownNow();
    }

    @Override
    public synchronized String describe() {
        int n = 0;
        for (List<Entry> l : byWorld.values()) n += l.size();
        return "test runner (no CommandDeck work slicer), " + n + " job" + (n == 1 ? "" : "s") + ", " + Math.max(0, WORKERS) + " worker thread" + (WORKERS == 1 ? "" : "s");
    }
}
