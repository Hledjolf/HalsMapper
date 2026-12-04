package halsmapper.core.path;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code findRoute}'s {@code trail} (contract 1.1, section 6a): the route as points to light. Along the way, no two
 * points are more than {@link #SPACING} blocks apart, and there's a point at every bend of more than
 * {@link #BEND_DEGREES} degrees. The same spacing underground and overland (HM-D062).
 *
 * <p>A bend is measured on the given path's own corners, between the direction {@link #BEND_SPAN} blocks before the
 * corner and the direction {@link #BEND_SPAN} blocks after it, so the one-block steps of a cell path don't count as
 * bends. Vertical turns count too (the top and bottom of a shaft).
 */
public final class Trail {
    /** At most this many blocks along the route between two points. */
    public static final int SPACING = 6;
    /** A corner turning more than this is a bend, and gets a point. */
    public static final int BEND_DEGREES = 30;
    /** How far before and after a corner its directions are taken from. */
    static final int BEND_SPAN = 4;
    /** A bend this close (along the route) to the last point gets none of its own. */
    static final int BEND_MIN_GAP = 2;

    private Trail() {}

    /** The trail along {@code path} (in walking order), from its first point to its last. */
    public static List<Pos> along(List<Pos> path) {
        List<Pos> out = new ArrayList<>();
        // The path without repeats, a block at a time, remembering where its own corners are.
        List<Pos> d = new ArrayList<>();
        List<Boolean> corner = new ArrayList<>();
        for (Pos b : path) {
            if (b == null) continue;
            if (d.isEmpty()) {
                d.add(b);
                corner.add(false);
                continue;
            }
            Pos a = d.get(d.size() - 1);
            if (a.equals(b)) continue;
            double len = Math.sqrt((double) a.dist2(b));
            int k = (int) Math.ceil(len);
            for (int t = 1; t < k; t++) {
                Pos q = new Pos(a.x + (int) Math.round((double) (b.x - a.x) * t / k),
                    a.y + (int) Math.round((double) (b.y - a.y) * t / k), a.z + (int) Math.round((double) (b.z - a.z) * t / k));
                if (!q.equals(d.get(d.size() - 1))) {
                    d.add(q);
                    corner.add(false);
                }
            }
            d.add(b);
            corner.add(true);
        }
        if (d.isEmpty()) return out;
        out.add(d.get(0));
        double run = 0;
        for (int k = 1; k < d.size(); k++) {
            double step = Math.sqrt((double) d.get(k).dist2(d.get(k - 1)));
            if (run + step > SPACING + 1e-9 && !d.get(k - 1).equals(out.get(out.size() - 1))) {
                out.add(d.get(k - 1));
                run = 0;
            }
            run += step;
            if (k < d.size() - 1 && corner.get(k) && run >= BEND_MIN_GAP && bend(d, k)) {
                out.add(d.get(k));
                run = 0;
            }
        }
        Pos last = d.get(d.size() - 1);
        if (!last.equals(out.get(out.size() - 1))) out.add(last);
        return out;
    }

    /** True when the path turns by more than {@link #BEND_DEGREES} at dense point {@code i}. */
    static boolean bend(List<Pos> d, int i) {
        Pos p = d.get(i);
        int a = i;
        while (a > 0 && d.get(a).dist2(p) < (long) BEND_SPAN * BEND_SPAN) a--;
        int b = i;
        while (b < d.size() - 1 && d.get(b).dist2(p) < (long) BEND_SPAN * BEND_SPAN) b++;
        Pos u = d.get(a), v = d.get(b);
        double ux = p.x - u.x, uy = p.y - u.y, uz = p.z - u.z;
        double vx = v.x - p.x, vy = v.y - p.y, vz = v.z - p.z;
        double lu = Math.sqrt(ux * ux + uy * uy + uz * uz), lv = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (lu < BEND_MIN_GAP || lv < BEND_MIN_GAP) return false;
        double cos = (ux * vx + uy * vy + uz * vz) / (lu * lv);
        return cos < Math.cos(Math.toRadians(BEND_DEGREES));
    }

    /** The largest straight-line gap between two of {@code trail}'s points in a row (for tests and the self-test). */
    public static double longestGap(List<Pos> trail) {
        double worst = 0;
        for (int i = 1; i < trail.size(); i++) worst = Math.max(worst, Math.sqrt((double) trail.get(i).dist2(trail.get(i - 1))));
        return worst;
    }
}
