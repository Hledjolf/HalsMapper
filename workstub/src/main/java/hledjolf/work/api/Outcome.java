// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

/**
 * How a job ended.
 *
 * @param state {@code DONE}, {@code FAILED} or {@code CANCELLED}
 * @param result the job's result when {@code DONE}, else null
 * @param reason why it failed or was cancelled, else null
 * @param microsUsed the job's time over all its steps
 */
public record Outcome(JobState state, Object result, String reason, long microsUsed) {}
