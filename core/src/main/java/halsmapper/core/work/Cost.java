package halsmapper.core.work;

/**
 * A grain's running cost on this thread, measured from the slice (the core reads no clock of its own), for
 * deciding whether another grain fits what's left. CommandDeck's strict mode counts a step that runs 200 µs or
 * more past its slice, so the estimate is the slowest of the last {@link #RECENT} grains (a job's grains are often
 * of two kinds, a cheap one and a section read, and the cheap ones mustn't talk the estimate down), never less than
 * the floor the job starts from, and never more than {@link #CAP}.
 *
 * <p>Why measured: a fixed guess fits one machine. The self-test of 2026-11-11 (strict mode, a 3 ms slice) read a
 * section in about 1 ms on average, mixed sections more, against fixed estimates of 0.55-0.6 ms, so a read started
 * with 0.6 ms left overran by about 0.35 ms, three times, and failed the ore finder.
 *
 * <p>Without a clock (tests: {@link Slice#microsLeft()} answers {@code Long.MAX_VALUE}) nothing is measured and
 * every grain fits, so slicing in tests is decided by {@link Slice#expired()} alone, as before.
 */
public final class Cost {
    /** Highest the estimate goes: a grain slower than this (a collector pause) says little about the next one. */
    public static final long CAP = 3000;
    /** Grains remembered. */
    static final int RECENT = 16;

    private final long floor;
    private final long[] recent = new long[RECENT];
    private int next;
    private long micros;

    /** @param floorMicros the starting estimate, and the least it ever comes down to */
    public Cost(long floorMicros) {
        this.floor = floorMicros;
        this.micros = floorMicros;
    }

    /** The current estimate, in microseconds. */
    public long micros() {
        return micros;
    }

    /** True when the slice has at least the estimate left (or doesn't know its clock). Doesn't look at expiry. */
    public boolean fits(Slice slice) {
        long left = slice.microsLeft();
        return left == Long.MAX_VALUE || left >= micros;
    }

    /** Call before a grain: the microseconds left then, for {@link #measure}. */
    public static long mark(Slice slice) {
        return slice.microsLeft();
    }

    /** Folds in one grain that began with {@code before} microseconds left. */
    public void measure(long before, Slice slice) {
        long after = slice.microsLeft();
        if (before == Long.MAX_VALUE || after == Long.MAX_VALUE) return;
        note(before - after);
    }

    /** Folds in one grain's time. */
    public void note(long used) {
        if (used <= 0) return;
        recent[next] = Math.min(CAP, used);
        next = (next + 1) % RECENT;
        long m = floor;
        for (long r : recent) m = Math.max(m, r);
        micros = m;
    }
}
