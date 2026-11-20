package halsmapper.core.dnc;

/**
 * Port: the world's own generator, asked for the original version of a chunk without touching the world
 * (V1.0 §6.1, probes P2 and P2b). The game answers asynchronously; the core only polls, a ticket at a time.
 */
public interface GeneratorSource {
    /** The world-generation version the server runs now, or null when the game doesn't say. */
    String currentVersion();

    /** The version the save records as having made the world, or null when it records none. */
    String recordedVersion();

    /** True when the generator can still be asked to generate with this (older) version (P2b). */
    boolean canGenerateWith(String version);

    /**
     * Asks for a chunk column. {@code version} null means the current generator. Returns a ticket (0 or
     * more), or -1 when the request is refused at once.
     */
    int request(int cx, int cz, String version);

    /** The ticket's state: PENDING, READY with its sections, or FAILED with a reason. */
    BaselineColumn poll(int ticket);

    /** Forgets a ticket and drops its data; called after the diff, on failure and on cancel. */
    void release(int ticket);
}
