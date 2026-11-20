// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

public enum JobState {
    /** Submitted, not yet run. */
    WAITING,
    RUNNING,
    /** Its {@code compute} work is on a worker thread: not stepped, not eligible, not starving. */
    COMPUTING,
    /** By the owner or an operator. */
    PAUSED,
    DONE,
    FAILED,
    CANCELLED;

    public boolean finished() {
        return this == DONE || this == FAILED || this == CANCELLED;
    }
}
