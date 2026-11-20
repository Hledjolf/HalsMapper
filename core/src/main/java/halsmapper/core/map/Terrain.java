package halsmapper.core.map;

import java.util.Locale;

/**
 * What a map cell shows (design V1.3 §3). Underground sheets use BLANK (fog: not drawn), ROCK, FLOOR, WATER and
 * LAVA; the overworld sheet uses the surface classes. Each has a text-map character (renderer 2).
 */
public enum Terrain {
    BLANK(' '), ROCK('#'), FLOOR('.'), WATER('~'), LAVA('%'), GRASS(','), TREES('T'), SAND('_'), STONE('='), SNOW('\'');

    public final char ch;

    Terrain(char ch) {
        this.ch = ch;
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
