package halsmapper.core.map;

import java.util.Locale;

/**
 * Marks drawn over a map cell (design V1.3 §3). ROUTE, FADED and DECOY are the dotted line (a decoy is drawn
 * exactly like the route; the data keeps it apart for tests and operators). Each has a text-map character.
 */
public enum Symbol {
    ROUTE('+'),
    /** A route cell left out on a {@code worn} map. */
    FADED('\0'),
    /** The {@code decoy} map's fake branch: drawn as the route. */
    DECOY('+'),
    START('S'),
    ENTRANCE('E'),
    TREASURE('X'),
    /** The route leaves this sheet downwards / upwards, to the next sheet. */
    DOWN('v'),
    UP('^'),
    /** The route arrives here from the previous sheet. */
    LINK_IN('o'),
    POOL('w'),
    ORE('$'),
    LIGHT('!'),
    CLUTTER('&'),
    LANDMARK('*');

    /** The text-map character; '\0' draws nothing over the terrain. */
    public final char ch;

    Symbol(char ch) {
        this.ch = ch;
    }

    public String id() {
        switch (this) {
            case LINK_IN: return "linkIn";
            default: return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Drawn as a dot of the route line. */
    public boolean isLine() {
        return this == ROUTE || this == DECOY;
    }
}
