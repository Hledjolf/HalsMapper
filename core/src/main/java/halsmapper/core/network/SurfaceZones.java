package halsmapper.core.network;

/**
 * Port: the zone and biome at a surface column, from the game's world generator (V1.2 §1.7, probe P12), for the
 * survey record's Surface part. Asked and polled on the world's thread only, never from the analysis (a worker):
 * the generator answers on its own thread, so asking never blocks.
 */
public interface SurfaceZones {
    /** The answer while it's still being worked out: ask again on a later step. */
    String[] PENDING = new String[0];
    /** No answer (no generator, a failure, a timeout): the record keeps what the terrain gave. */
    String[] UNKNOWN = new String[0];

    /**
     * Starts (on first call) or polls the lookup for block column (x, z). Returns {@link #PENDING}, {@link #UNKNOWN},
     * or {zone, biome} as stable names (either may be null). Once it has answered, the adapter may forget it.
     */
    String[] zoneBiome(int x, int z);
}
