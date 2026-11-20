package halsmapper.core.work;

/**
 * When to start another grain within a step. CommandDeck's strict mode counts a step that runs 200 µs or more past
 * its slice, so a job whose grains take a fair part of a millisecond starts one only when it fits, not merely
 * while the slice hasn't expired. The first grain of a step always runs, else a job given a short slice (the
 * minimum is 200 µs) would never move. A job that drives another passes its pace along, so "first" means first
 * in the whole step.
 */
public final class Pace {
    private boolean started;

    /** Call at the start of a step: the next grain is its first. */
    public Pace begin() {
        started = false;
        return this;
    }

    /**
     * True when another grain may start: the slice hasn't expired, and the grain is the step's first, or the slice
     * doesn't know its clock (tests), or at least {@code micros} are left (the grain's worst time on a server, less
     * what strict mode allows over).
     */
    public boolean room(Slice slice, long micros) {
        if (slice.expired()) return false;
        if (!started) {
            started = true;
            return true;
        }
        long left = slice.microsLeft();
        return left == Long.MAX_VALUE || left >= micros;
    }

    /** As {@link #room(Slice, long)}, with a measured estimate of the grain ({@link Cost}). */
    public boolean room(Slice slice, Cost cost) {
        return room(slice, cost.micros());
    }

    /** True when a grain has run in this step already (so the next one isn't the first). */
    public boolean started() {
        return started;
    }
}
