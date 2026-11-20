// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

/**
 * A resumable job. Each call works until the slice says time's up, then returns; the job keeps its own state
 * between calls. Called on the job's world's thread, never two at once.
 */
@FunctionalInterface
public interface Job {
    Step step(Slice slice);
}
