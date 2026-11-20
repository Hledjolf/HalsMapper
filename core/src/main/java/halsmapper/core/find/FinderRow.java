package halsmapper.core.find;

import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.scan.ScanOrder;
import halsmapper.core.text.Words;

/**
 * One result (design V1.0 §3): what, where, how far, which way, how many. Rows sort by band first (the
 * player's own level first), then distance, then position.
 */
public final class FinderRow implements Comparable<FinderRow> {
    /** Block, fluid or role key the row is about. */
    public final String key;
    /** Text for the list, e.g. "Copper ore vein (14)". */
    public final String label;
    /** The member nearest the player. */
    public final Pos pos;
    /** Straight-line paces from the query's centre. */
    public final int distance;
    /** Band rank of {@link #pos} (0 = the player's level, then +1, -1, +2 ...). */
    public final int band;
    /** "12 paces north-east, 3 below you". */
    public final String where;
    /** Cells in a vein, pool or cluster; mobs of a role. */
    public final int count;
    /** The count is a lower bound (a section's list was capped). */
    public final boolean atLeast;

    public FinderRow(String key, String label, Pos pos, int distance, int band, String where, int count, boolean atLeast) {
        this.key = key;
        this.label = label;
        this.pos = pos;
        this.distance = distance;
        this.band = band;
        this.where = where;
        this.count = count;
        this.atLeast = atLeast;
    }

    /** Builds a row, filling distance, band and the words from the query's centre. */
    public static FinderRow of(FinderQuery q, int sectionSize, Lang lang, String key, String label, Pos pos, int count, boolean atLeast) {
        int band = ScanOrder.rank(Math.floorDiv(pos.y, sectionSize) - Math.floorDiv(q.centre.y, sectionSize));
        return new FinderRow(key, label, pos, q.centre.distance(pos), band, lang == null ? null : Words.where(lang, q.centre, pos), count, atLeast);
    }

    @Override
    public int compareTo(FinderRow o) {
        if (band != o.band) return Integer.compare(band, o.band);
        if (distance != o.distance) return Integer.compare(distance, o.distance);
        int c = pos.compareTo(o.pos);
        return c != 0 ? c : key.compareTo(o.key);
    }

    @Override
    public String toString() {
        return label + " @" + pos + " d" + distance + " b" + band;
    }
}
