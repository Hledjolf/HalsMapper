package halsmapper.core.find;

import halsmapper.core.geom.Pos;

/**
 * {@code find <kind> <what> [radius N] [up N] [down N] [exposed|all]} (design V1.0 §3), from a command, the
 * Survey page or another part of the mod.
 */
public final class FinderQuery {
    public final FinderKind kind;
    /** A key, a class, a word in a key ("copper"), or {@code any}. See {@link Match}. */
    public final String what;
    public final Pos centre;
    public int radiusChunks = 4;
    /** Bands above and below; -1 = to the world's limit. */
    public int bandsUp = -1;
    public int bandsDown = -1;
    /** Only blocks with an open face. Buried ores need {@link #operator} as well. */
    public boolean exposedOnly = true;
    /** Asked by an operator (or a Creative player the operator allowed buried ores). */
    public boolean operator;
    /** False: unloaded chunks are reported at once, not waited for (contract calls, which can't wait 10 minutes). */
    public boolean waitForUnloaded = true;

    public FinderQuery(FinderKind kind, String what, Pos centre) {
        this.kind = kind;
        this.what = what == null || what.isEmpty() ? "any" : what;
        this.centre = centre;
    }

    public FinderQuery radius(int chunks) {
        this.radiusChunks = chunks;
        return this;
    }

    public FinderQuery bands(int up, int down) {
        this.bandsUp = up;
        this.bandsDown = down;
        return this;
    }

    public FinderQuery all() {
        this.exposedOnly = false;
        return this;
    }

    public FinderQuery asOperator() {
        this.operator = true;
        return this;
    }
}
