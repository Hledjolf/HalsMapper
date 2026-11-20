// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

import java.util.function.Supplier;

/**
 * What a step returns: not finished, finished with a result, given up with a reason, or arithmetic to run off the
 * game thread.
 */
public sealed interface Step permits Step.Continue, Step.Done, Step.Failed, Step.Compute {
    /** Not finished; call again on a later tick. */
    Step CONTINUE = new Continue();

    static Step done(Object result) {
        return new Done(result);
    }

    static Step failed(String reason) {
        return new Failed(reason);
    }

    /**
     * Runs {@code work} on a worker thread, costing no tick time; the job's next step reads it from
     * {@link Slice#result()}. {@code work} gets copies only: it must never touch the game or anything it owns.
     * Only from a step whose {@link Slice#workerRoom()} was true: otherwise the job fails.
     */
    static Step compute(Supplier<?> work) {
        return new Compute(work);
    }

    record Continue() implements Step {}

    /** Finished; the result is the owner's. */
    record Done(Object result) implements Step {}

    /** Gave up; the reason is logged and given to the listeners. */
    record Failed(String reason) implements Step {}

    /** Arithmetic over copied data, for a worker thread. */
    record Compute(Supplier<?> work) implements Step {}
}
