package halsmapper.core.describe;

import halsmapper.core.geom.Pos;

import java.util.List;

/**
 * Port: what lives near a place, and what a player knows of it, for signs of life (V1.1 §4.3.7). On the world's thread.
 */
public interface Life {
    /** The creature roles the spawners within {@code radius} blocks of a position spawn, nearest spawner first. */
    List<String> roles(String world, Pos at, int radius);

    /**
     * Whether the player knows of this creature: KnowItAll's {@code knows} when it's installed, else the game's own
     * Memories. Null player: nobody's asking, so nothing is named.
     */
    boolean knows(String player, String role);
}
