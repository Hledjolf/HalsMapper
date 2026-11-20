// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

/** Served in this order: {@code INTERACTIVE} first, then what it leaves split 3 to 1 between the other two. */
public enum Priority {
    /** Someone is waiting on it now: a player's command, an open window. */
    INTERACTIVE,
    /** Work a player asked for, but isn't waiting on. */
    NORMAL,
    /** Housekeeping: caches, whole-world inventories. */
    BACKGROUND
}
