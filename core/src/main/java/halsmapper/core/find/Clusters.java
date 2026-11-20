package halsmapper.core.find;

import halsmapper.core.geom.Pos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Groups cells of the same key into 26-connected clusters (veins, pools, block clusters). Deterministic. */
public final class Clusters {
    private Clusters() {}

    /** A cluster: its key and cells (sorted). */
    public static final class Group {
        public final String key;
        public final List<Pos> cells = new ArrayList<>();

        Group(String key) {
            this.key = key;
        }

        /** The cell nearest {@code to}; ties go to the lower position. */
        public Pos nearest(Pos to) {
            Pos best = null;
            for (Pos p : cells) {
                if (best == null || p.dist2(to) < best.dist2(to)) best = p;
            }
            return best;
        }
    }

    /** Positions with their keys, as parallel lists. */
    public static List<Group> of(List<Pos> cells, List<String> keys) {
        Map<Pos, String> at = new HashMap<>();
        List<Pos> sorted = new ArrayList<>();
        for (int i = 0; i < cells.size(); i++) {
            if (at.put(cells.get(i), keys.get(i)) == null) sorted.add(cells.get(i));
        }
        Collections.sort(sorted);
        Map<Pos, Boolean> seen = new HashMap<>();
        List<Group> out = new ArrayList<>();
        ArrayDeque<Pos> queue = new ArrayDeque<>();
        for (Pos start : sorted) {
            if (seen.containsKey(start)) continue;
            String key = at.get(start);
            Group g = new Group(key);
            seen.put(start, Boolean.TRUE);
            queue.add(start);
            while (!queue.isEmpty()) {
                Pos p = queue.poll();
                g.cells.add(p);
                for (int dy = -1; dy <= 1; dy++)
                    for (int dz = -1; dz <= 1; dz++)
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dx == 0 && dy == 0 && dz == 0) continue;
                            Pos q = p.offset(dx, dy, dz);
                            if (seen.containsKey(q) || !key.equals(at.get(q))) continue;
                            seen.put(q, Boolean.TRUE);
                            queue.add(q);
                        }
            }
            Collections.sort(g.cells);
            out.add(g);
        }
        return out;
    }
}
