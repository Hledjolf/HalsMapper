package halsmapper.core.scan;

/** Port: time, from the adapter (the core never reads the clock itself). */
public interface Clock {
    /** Wall time in milliseconds; only differences matter. */
    long nowMillis();

    /** The game tick, recorded in summaries. */
    long tick();
}
