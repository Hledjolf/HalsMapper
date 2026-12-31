package halsmapper.core.places;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;

/**
 * Where {@code /hm route show} puts its markers: spaced along the way, closer together on a short one. A route of 20
 * blocks used to get marks only at its two ends, under the player's own arrow and under the target's marker.
 */
public final class RouteMarks {
    /** Blocks between marks on a long route, in caves and over open ground. */
    static final int CAVE = 8, GROUND = 32;
    /** A short route still gets about this many. */
    static final int FEW = 5;
    /** A very long one gets no more than about this many. */
    static final int MOST = 60;

    private RouteMarks() {}

    public static List<Pos> along(List<WalkRoute.Leg> legs) {
        List<List<Pos>> ways = new ArrayList<>();
        List<Boolean> ground = new ArrayList<>();
        for (WalkRoute.Leg l : legs) {
            ways.add(l.route.polyline);
            ground.add(l.overland());
        }
        return along(ways, ground);
    }

    /** The marks in walking order: never where the player starts, always where each stretch ends. */
    static List<Pos> along(List<List<Pos>> ways, List<Boolean> ground) {
        double total = 0;
        for (List<Pos> w : ways) for (int i = 1; i < w.size(); i++) total += Math.sqrt(w.get(i).dist2(w.get(i - 1)));
        List<Pos> out = new ArrayList<>();
        Pos start = null;
        for (int k = 0; k < ways.size(); k++) {
            List<Pos> w = ways.get(k);
            double every = Math.max(total / MOST, Math.min(ground.get(k) ? GROUND : CAVE, total / FEW));
            double walked = 0;
            for (int i = 0; i < w.size(); i++) {
                Pos p = w.get(i);
                if (start == null) start = p;
                if (i > 0) walked += Math.sqrt(p.dist2(w.get(i - 1)));
                boolean last = i == w.size() - 1;
                if (!last && walked < every) continue;
                walked = 0;
                if (p.equals(start) || !out.isEmpty() && out.get(out.size() - 1).equals(p)) continue;
                out.add(p);
            }
        }
        if (out.isEmpty() && start != null) out.add(start);
        return out;
    }
}
