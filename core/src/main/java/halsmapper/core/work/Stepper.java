package halsmapper.core.work;

import java.util.function.Supplier;

/**
 * A resumable job (design README §5): called once per slice, it works grain by grain until the slice expires,
 * keeps its own state between calls, and says whether it's finished. The adapter wraps each one as a
 * {@code hledjolf.work.api.Job}.
 *
 * <p>Off the game thread (V1.1 §2.9.3): a step that has copied what it needs, and found
 * {@link Slice#workerRoom()} true in that same step, returns {@link Status#COMPUTE}; the runner then takes
 * {@link #computation()} and runs it on a worker. The job isn't stepped until it finishes; its next step reads the
 * value with {@link Slice#result()}. A computation must never touch the game, only the job's own copies.
 */
public interface Stepper {
    enum Status { CONTINUE, DONE, FAILED, COMPUTE }

    Status step(Slice slice);

    /** Why it failed, when {@link #step} returned FAILED; otherwise null. */
    default String failure() {
        return null;
    }

    /** The pure work to run on a worker, right after {@link #step} returned COMPUTE; otherwise null. */
    default Supplier<Object> computation() {
        return null;
    }
}
