// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

import java.util.function.Consumer;

/** A submitted job. Any thread may use it; pause, resume and cancel take effect before the job's next step. */
public interface JobHandle {
    String id();

    JobState state();

    void pause();

    void resume();

    /** Cancels the job before its next step; a step already running finishes. */
    void cancel();

    /**
     * Called on the job's world's thread once the job has ended. A listener added after that is called at once,
     * on that thread, so it's never lost.
     */
    void onFinish(Consumer<Outcome> listener);
}
