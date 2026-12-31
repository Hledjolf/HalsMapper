package halsmapper.core.work;

import java.util.function.Supplier;

/**
 * A job that takes the shared lock itself, only for the parts of a step that need what's shared, and does its slow work (a
 * copy of the world) between them. Anything that waits for the lock then waits for a part, not for a whole step. Run
 * inside another job, or without a lock, it's an ordinary {@link Stepper}.
 */
public interface LockedInParts extends Stepper {
    /** The shared lock, as the runner offers it. */
    interface Guard {
        <T> T under(Supplier<T> part);
    }

    /** No lock of its own: the caller holds it already, or there's none. */
    Guard HELD = new Guard() {
        @Override
        public <T> T under(Supplier<T> part) {
            return part.get();
        }
    };

    /** As {@link #step(Slice)}, called without the lock. */
    Status step(Slice slice, Guard lock);
}
