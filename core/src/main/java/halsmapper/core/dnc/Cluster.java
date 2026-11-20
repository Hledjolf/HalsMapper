package halsmapper.core.dnc;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;

import java.util.Collections;
import java.util.List;

/**
 * Changed cells that touch (26-connected) and belong to one group: built (placed and replaced), dug
 * (removed) or fluid (V1.0 §6.3).
 */
public final class Cluster {
    public final CellKind.Group group;
    /** The cells, sorted by y, z, x. */
    public final List<ChangeSet.Change> cells;
    public final Box box;
    /** Mean position, rounded to whole blocks. */
    public final Pos centroid;
    /** Up to three most common new block keys (built clusters) or fluid keys (fluid clusters); empty when dug. */
    public final List<String> topKeys;
    /** Set by {@link ShapeClassifier}. */
    public Shape shape = Shape.SCATTER;

    public Cluster(CellKind.Group group, List<ChangeSet.Change> cells, List<String> topKeys) {
        this.group = group;
        this.cells = Collections.unmodifiableList(cells);
        this.topKeys = Collections.unmodifiableList(topKeys);
        this.box = new Box();
        long sx = 0, sy = 0, sz = 0;
        for (ChangeSet.Change c : cells) {
            box.add(c.x, c.y, c.z);
            sx += c.x;
            sy += c.y;
            sz += c.z;
        }
        int n = Math.max(1, cells.size());
        this.centroid = new Pos((int) Math.round((double) sx / n), (int) Math.round((double) sy / n), (int) Math.round((double) sz / n));
    }

    public int count() {
        return cells.size();
    }

    @Override
    public String toString() {
        return group + " " + shape.id() + " x" + count() + " " + box;
    }
}
