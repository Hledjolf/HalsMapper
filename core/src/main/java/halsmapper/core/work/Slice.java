package halsmapper.core.work;

/**
 * Port: one turn of work. The adapter backs it with CommandDeck's work slicer ({@code hledjolf.work.api.Slice},
 * CommandDeck 1.3); tests back it with {@link Slices}. The core never schedules anything itself (HM-D004).
 */
public interface Slice {
    /** Time's up: return after the current grain (one section, one layer). */
    boolean expired();

    /** Progress in the job's own units; total -1 when unknown. */
    void progress(long done, long total);

    /**
     * Microseconds left in this slice (negative once overrun), for a job whose grains are big enough to need it:
     * start a grain only when it fits, since an overrun of 200 µs or more counts against the job in CommandDeck's
     * strict mode. Default: unknown, so only {@link #expired()} decides.
     */
    default long microsLeft() {
        return Long.MAX_VALUE;
    }

    /**
     * False when the runner has no worker threads at all: a job that would compute must take its sliced path
     * (the same work as ordinary resumable steps). Default: no workers.
     */
    default boolean workersAvailable() {
        return false;
    }

    /**
     * True reserves a worker place for this step: a step that returns {@link Stepper.Status#COMPUTE} must have
     * asked and got true in the same step. While false (the shared queue is full), copy nothing and continue.
     */
    default boolean workerRoom() {
        return false;
    }

    /** The value of the job's last computation, on the step after it finished; rethrows what it threw. */
    default Object result() {
        return null;
    }
}
