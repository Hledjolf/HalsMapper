package halsmapper.hytale.work;

import halsmapper.core.work.Stepper;

import java.util.function.Consumer;

/**
 * Where Hal's Mapper's jobs run (design V1.0 §1.4). The real runner is CommandDeck's work slicer
 * ({@link CommandDeckRunner}). Without it, a test-only runner steps each job once per tick
 * ({@link TestRunner}, only with {@code -Dhalsmapper.testScheduler=1}); otherwise jobs are refused
 * ({@link Unavailable}).
 */
public interface WorkRunner {
    String OWNER = "Hledjolf:HalsMapper";

    /** Job priorities, as V1.0 §1.4 assigns them. */
    enum Priority { INTERACTIVE, NORMAL, BACKGROUND }

    /**
     * Submits a job; {@code done} is called once, on the job's world thread, with DONE, FAILED or null (cancelled).
     * Returns null when accepted, else a message for people saying why it was refused.
     */
    String submit(String name, Priority priority, String world, String player, Stepper job, Consumer<Stepper.Status> done);

    /** For {@code /hm scan status}. */
    String describe();

    /** Ends what this runner started (the test runner's ticker). */
    default void shutdown() {}

    /** Refuses every job with one message. */
    final class Unavailable implements WorkRunner {
        private final String reason;

        public Unavailable(String reason) {
            this.reason = reason;
        }

        @Override
        public String submit(String name, Priority priority, String world, String player, Stepper job, Consumer<Stepper.Status> done) {
            return reason;
        }

        @Override
        public String describe() {
            return "no work slicer: " + reason;
        }
    }
}
