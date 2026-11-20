package halsmapper.core.map;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;

/**
 * Cuts a route's walk into sheets (design V1.3 §2). Bands follow the route's walk level: a new sheet starts when
 * the route has gone more than {@code band} blocks below the sheet's top (or above its bottom), and at every drop
 * or climb of {@code step}+ blocks (a vertical change of that much within 3 blocks horizontally). At most
 * {@code maxSheets}: past that, the shortest neighbouring underground bands merge. The overworld part, if any, is
 * always sheet 1 on its own.
 */
public final class Bands {
    private Bands() {}

    /** A sheet's share of the walk: indexes [from, to). Shaft points inside a drop don't widen the band. */
    public static final class Segment {
        public int from;
        public int to;
        public final boolean overworld;
        public int minY = Integer.MAX_VALUE;
        public int maxY = Integer.MIN_VALUE;

        Segment(int from, boolean overworld) {
            this.from = from;
            this.to = from;
            this.overworld = overworld;
        }

        void level(int y) {
            if (y < minY) minY = y;
            if (y > maxY) maxY = y;
        }

        public int length() {
            return to - from;
        }

        @Override
        public String toString() {
            return (overworld ? "overworld " : "") + "[" + from + "," + to + ") y " + minY + ".." + maxY;
        }
    }

    private static int flat(Pos a, Pos b) {
        return Math.max(Math.abs(a.x - b.x), Math.abs(a.z - b.z));
    }

    /**
     * @param walk the route at about one block per point, start to end
     * @param overworldEnd how many leading points are above ground (sheet 1); 0 for none
     */
    public static List<Segment> slice(List<Pos> walk, int overworldEnd, int band, int step, int maxSheets) {
        List<Segment> out = new ArrayList<>();
        int n = walk.size();
        if (n == 0) return out;
        int i = 0;
        if (overworldEnd > 0) {
            Segment o = new Segment(0, true);
            for (; i < Math.min(overworldEnd, n); i++) o.level(walk.get(i).y);
            o.to = i;
            out.add(o);
        }
        Segment cur = null;
        while (i < n) {
            Pos p = walk.get(i);
            if (cur == null) {
                cur = new Segment(i, false);
                out.add(cur);
            }
            // A drop or climb: the farthest point still within 3 blocks horizontally of here.
            int k = i;
            while (k + 1 < n && flat(walk.get(k + 1), p) <= 3) k++;
            if (k > i && Math.abs(walk.get(k).y - p.y) >= step) {
                cur.level(p.y);
                cur.to = k; // the shaft's points ride with this sheet, without widening its band
                cur = new Segment(k, false);
                out.add(cur);
                i = k;
                continue;
            }
            if (cur.length() > 0 && (p.y < cur.maxY - band || p.y > cur.minY + band)) {
                cur = new Segment(i, false);
                out.add(cur);
            }
            cur.level(p.y);
            i++;
            cur.to = i;
        }
        for (Segment g : out) {
            if (g.minY == Integer.MAX_VALUE) {
                for (int j = g.from; j < g.to; j++) g.level(walk.get(j).y);
            }
        }
        while (out.size() > maxSheets) {
            int best = -1, bestLen = Integer.MAX_VALUE;
            for (int s = 0; s + 1 < out.size(); s++) {
                if (out.get(s).overworld || out.get(s + 1).overworld) continue;
                int len = out.get(s).length() + out.get(s + 1).length();
                if (len < bestLen) {
                    bestLen = len;
                    best = s;
                }
            }
            if (best < 0) break;
            Segment a = out.get(best), b = out.remove(best + 1);
            a.to = b.to;
            a.level(b.minY);
            a.level(b.maxY);
        }
        return out;
    }
}
