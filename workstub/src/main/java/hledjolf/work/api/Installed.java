// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

/** Where the hosting mod installs the slicer, once per game process. Consumers use {@link Work#lookup()}. */
public final class Installed {
    private static volatile Work current;

    private Installed() {}

    static Work current() {
        return current;
    }

    /** Installs the slicer. Only the first call counts, so no other mod can replace it. */
    public static synchronized boolean install(Work work) {
        if (current != null || work == null) return false;
        current = work;
        return true;
    }
}
