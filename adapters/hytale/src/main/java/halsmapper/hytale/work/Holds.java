package halsmapper.hytale.work;

import java.util.Map;
import java.util.TreeMap;

/**
 * How long each kind of work held Hal's Mapper's lock, and waited for it. A world's thread that waits for the lock stops
 * that world, so nothing that runs on its own (a job's step, the minute's save) may hold it longer than {@link #LIMIT_MS}.
 * Any thread.
 */
public final class Holds {
    public static final long LIMIT_MS = 5;

    private static final class Line {
        long times, longest, longestWait, over, overWaits, withCollection;
    }

    private final Map<String, Line> lines = new TreeMap<>();
    /** Set by the self-test: each hold also asks whether the garbage collector ran in it. */
    public volatile boolean watching;

    /** For {@link #held}: the collector's time so far, or -1 when nobody is watching. */
    public long mark() {
        return watching ? CommandDeckRunner.gcMillis() : -1;
    }

    /** One hold by {@code who}, after waiting {@code waitNanos}. */
    public void held(String who, long waitNanos, long heldNanos, long mark) {
        held(who, waitNanos, heldNanos, mark, null);
    }

    /** The same; {@code parts} says what a long one was made of. */
    public void held(String who, long waitNanos, long heldNanos, long mark, java.util.function.Supplier<String> parts) {
        boolean collected = mark >= 0 && heldNanos > LIMIT_MS * 1_000_000 && CommandDeckRunner.gcMillis() != mark;
        synchronized (this) {
            Line l = lines.computeIfAbsent(who, k -> new Line());
            l.times++;
            l.longestWait = Math.max(l.longestWait, waitNanos);
            if (waitNanos > LIMIT_MS * 1_000_000) l.overWaits++;
            if (collected) {
                l.withCollection++;
                return;
            }
            l.longest = Math.max(l.longest, heldNanos);
            if (heldNanos <= LIMIT_MS * 1_000_000) return;
            l.over++;
            if (mark >= 0 && parts != null && longOnes.size() < 40) longOnes.add(who + " " + heldNanos / 1000 + " us (job so far: " + parts.get() + ")");
        }
    }

    /** While watching: the first holds over the limit, and what they were made of. */
    private final java.util.List<String> longOnes = new java.util.ArrayList<>();

    public synchronized java.util.List<String> longOnes() {
        return new java.util.ArrayList<>(longOnes);
    }

    /** No hold may be longer than this, and of one kind of work no more than {@link #MOST_IN_1000} over {@link #LIMIT_MS}. */
    public static final long WORST_MS = 50, MOST_IN_1000 = 1;

    /** What breaks the rule, a line each: {@code never} may not go over the limit even once. Empty when nothing does. */
    public synchronized java.util.List<String> broken(String never) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Map.Entry<String, Line> e : lines.entrySet()) {
            Line l = e.getValue();
            if (l.longest > WORST_MS * 1_000_000) out.add(e.getKey() + " held it " + l.longest / 1000 + " us");
            if (e.getKey().equals(never) && l.over > 0) out.add(never + " went over " + LIMIT_MS + " ms");
            else if (l.over * 1000 > l.times * MOST_IN_1000) out.add(e.getKey() + ": " + l.over + " of " + l.times + " over " + LIMIT_MS + " ms");
        }
        return out;
    }

    public synchronized void clear() {
        lines.clear();
        longOnes.clear();
    }

    /** One line a kind of work. */
    public synchronized java.util.List<String> report() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Map.Entry<String, Line> e : lines.entrySet()) {
            Line l = e.getValue();
            out.add(e.getKey() + ": " + l.times + " holds, longest " + l.longest / 1000 + " us, " + l.over + " over " + LIMIT_MS + " ms ("
                + l.withCollection + " more with a collection in them); longest wait " + l.longestWait / 1000 + " us, " + l.overWaits + " waits over "
                + LIMIT_MS + " ms");
        }
        return out;
    }
}
