// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

import java.util.List;

/**
 * The shared work slicer: one per game process. Long jobs that must touch game state run on their world's thread
 * a slice at a time, inside a time budget per tick that every mod's jobs share.
 */
public interface Work {
    /** The slicer, or null when it isn't installed or hasn't started yet. */
    static Work lookup() {
        return Installed.current();
    }

    /** {@code "1.0"}. */
    String apiVersion();

    /** Submits a job: ok with its handle, or refused with a code. Any thread. */
    Submitted submit(JobSpec spec, Job job);

    /** Every job waiting, running or paused, in submission order. Any thread. */
    List<JobInfo> jobs();
}
