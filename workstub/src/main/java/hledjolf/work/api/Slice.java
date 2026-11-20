// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

/** One step's share of the tick. Check it often: nothing interrupts a step, and an overrun is charged as debt. */
public interface Slice {
    /** Microseconds left; negative once overrun. */
    long microsLeft();

    /** {@code microsLeft() <= 0}. */
    boolean expired();

    /** Progress in the job's own units, for {@code /deck work} and the owner's window; {@code total} -1 when unknown. */
    void progress(long done, long total);

    /** The last {@code compute}'s result; throws its error if the computation threw. Null before any. */
    Object result();

    /**
     * Whether a {@code compute} from this step will get a worker. True reserves a place in the queue for this step
     * (released if the step doesn't use it); false: don't copy yet. A {@code compute} without a reservation fails
     * the job ({@code no worker room}).
     */
    boolean workerRoom();

    /**
     * False when there are no workers at all (none set, or a game without threads): {@link #workerRoom()} will never
     * be true, and a {@code compute} fails the job ({@code no workers}). Use a sliced path, or tell the user.
     */
    boolean workersAvailable();
}
