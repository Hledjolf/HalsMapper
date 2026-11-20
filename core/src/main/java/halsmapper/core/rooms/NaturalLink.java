package halsmapper.core.rooms;

import halsmapper.core.geom.Pos;

/**
 * Where a constructed zone meets natural space (a cellar dug off a cave): the caller's way to the natural
 * analyzer's nearest node, so routes pass straight through (design V1.1 §2.6).
 */
public interface NaturalLink {
    /** The id of the natural node nearest an open cell just outside a portal, or null when there is none. */
    String nodeAt(Pos outside);
}
