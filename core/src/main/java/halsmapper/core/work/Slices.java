package halsmapper.core.work;

import java.util.function.Supplier;

/**
 * Slices for tests and for running small jobs inline. Not a scheduler: the real one is CommandDeck's. With
 * {@code workers} on, a job's computation (Status COMPUTE) runs inline at once, and its value is handed to the
 * job's next step, as a worker would.
 */
public final class Slices {
    private Slices() {}

    /** Never expires; no workers. */
    public static Slice unlimited() {
        return new Counting(Integer.MAX_VALUE, false, null);
    }

    /** Expires after {@code grains} calls to {@link Slice#expired()} have answered false; no workers. */
    public static Counting grains(int grains) {
        return new Counting(grains, false, null);
    }

    /** Runs a stepper to the end, one slice of {@code grains} at a time, without workers. */
    public static Run run(Stepper s, int grains, int maxSlices) {
        return run(s, grains, maxSlices, false);
    }

    /**
     * Runs a stepper, one slice of {@code grains} at a time; with {@code workers}, a COMPUTE runs its computation
     * inline and the next slice carries the value. Returns the final status and the slice count.
     */
    public static Run run(Stepper s, int grains, int maxSlices, boolean workers) {
        Run r = new Run();
        Object carried = null;
        for (int i = 0; i < maxSlices; i++) {
            Counting slice = new Counting(grains, workers, carried);
            carried = null;
            Stepper.Status st = s.step(slice);
            r.slices++;
            r.lastDone = slice.done;
            r.lastTotal = slice.total;
            if (st == Stepper.Status.COMPUTE) {
                if (!slice.reserved) throw new IllegalStateException("COMPUTE without a worker place reserved in that step");
                Supplier<Object> work = s.computation();
                if (work == null) throw new IllegalStateException("COMPUTE without a computation");
                carried = work.get();
                r.computes++;
                continue;
            }
            if (st != Stepper.Status.CONTINUE) {
                r.status = st;
                return r;
            }
        }
        r.status = Stepper.Status.CONTINUE;
        return r;
    }

    /** Runs to the end with unlimited slices and no workers; fails loudly if it never finishes. */
    public static Stepper.Status runToEnd(Stepper s) {
        return runToEnd(s, false);
    }

    /** Runs to the end with unlimited slices, with or without workers. */
    public static Stepper.Status runToEnd(Stepper s, boolean workers) {
        Run r = run(s, Integer.MAX_VALUE, 1000000, workers);
        if (r.status == Stepper.Status.CONTINUE) throw new IllegalStateException("job did not finish");
        return r.status;
    }

    public static final class Run {
        public Stepper.Status status;
        public int slices;
        public int computes;
        public long lastDone;
        public long lastTotal;
    }

    public static final class Counting implements Slice {
        private int left;
        private final boolean workers;
        private final Object result;
        boolean reserved;
        public long done = -1;
        public long total = -1;
        public int checks;

        Counting(int grains, boolean workers, Object result) {
            this.left = grains;
            this.workers = workers;
            this.result = result;
        }

        @Override
        public boolean expired() {
            checks++;
            if (left <= 0) return true;
            left--;
            return false;
        }

        @Override
        public void progress(long done, long total) {
            this.done = done;
            this.total = total;
        }

        @Override
        public boolean workersAvailable() {
            return workers;
        }

        @Override
        public boolean workerRoom() {
            if (workers) reserved = true;
            return workers;
        }

        @Override
        public Object result() {
            return result;
        }
    }
}
