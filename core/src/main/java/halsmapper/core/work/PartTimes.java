package halsmapper.core.work;

/**
 * Diagnostics: the longest time each named part of a job's steps took, measured from the slice's microseconds left
 * (the core reads no clock of its own). For finding which part of a step overruns CommandDeck's strict mode.
 */
public final class PartTimes {
    private final String[] names;
    private final long[] max;

    public PartTimes(String... names) {
        this.names = names;
        this.max = new long[names.length];
    }

    /** Records part {@code k}'s time since {@code before} (microseconds left when it began); returns now's. */
    public long note(int k, long before, Slice slice) {
        long now = slice.microsLeft();
        if (before == Long.MAX_VALUE || now == Long.MAX_VALUE) return now;
        long used = before - now;
        if (used > max[k]) max[k] = used;
        return now;
    }

    /** "copy 612us, store 40us, ..." */
    @Override
    public String toString() {
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < names.length; k++) {
            if (k > 0) b.append(", ");
            b.append(names[k]).append(' ').append(max[k]).append("us");
        }
        return b.toString();
    }
}
