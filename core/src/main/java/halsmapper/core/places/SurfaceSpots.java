package halsmapper.core.places;

import halsmapper.core.geom.Pos;
import halsmapper.core.world.Heightmap;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code findSites}' {@code orSurface} (contract 0.6, amended 2026-11-18, HM-D045; V1.2 §2.1): when no cave site
 * fits, a surface spot for the treasure. Open, dry, level ground a player can stand on, within
 * {@code minDistance}–{@code radius} of the start; with {@code reachable}, a straight walk there that never climbs more
 * than a block at a time, never drops more than {@link #MAX_DROP}, and never wades. Read from the survey's heights
 * alone (no live world), so it's cheap: a few thousand height reads.
 *
 * <p>Not yet: "beside a surface landmark when there is one". Landmarks are read from the live world (V1.1 §2.9.7);
 * spots are spread around the start instead.
 */
public final class SurfaceSpots {
    /** What the picker reads about a column. Heights as {@link Heightmap}: NONE or UNKNOWN when there's no answer. */
    public interface Ground {
        int ground(int x, int z);

        int top(int x, int z);

        /** A fluid stands just above the ground. */
        boolean wet(int x, int z);
    }

    /** Ring step and direction step of the search. */
    static final int RING_STEP = 6;
    static final int DIRECTIONS = 24;
    /** The most a walk may drop in one step (V1.2: a fall over 5 is a hazard; a treasure walk stays well under). */
    static final int MAX_DROP = 3;
    /** How far from the start the step rules don't apply yet: the player getting out of where they stand. */
    static final int LEAVING = 8;
    /** Spots offered are at least this far apart, so several answers aren't one place. */
    static final int SPREAD = 16;

    private SurfaceSpots() {
    }

    /** One spot: where to stand (the cell above the ground) and how far it is. */
    public static final class Spot {
        public final Pos pos;
        public final int distance;

        Spot(Pos pos, int distance) {
            this.pos = pos;
            this.distance = distance;
        }
    }

    private static boolean known(int h) {
        return h != Heightmap.NONE && h != Heightmap.UNKNOWN;
    }

    /** Nearest first, at most {@code limit}, none closer than {@link #SPREAD} to another. */
    public static List<Spot> find(Ground g, Pos near, int minDistance, int radius, boolean reachable, int limit) {
        return find(g, near, minDistance, radius, reachable, limit, new int[5], p -> false);
    }

    /** Why spots were left out, by index: unknown, covered, wet, uneven, no walk there. */
    public static String diag(int[] d) {
        return d[0] + " unsurveyed, " + d[1] + " under something, " + d[2] + " wet, " + d[3] + " uneven, " + d[4] + " no walk there";
    }

    /** As above, counting the points left out into {@code diag} (see {@link #diag}). */
    public static List<Spot> find(Ground g, Pos near, int minDistance, int radius, boolean reachable, int limit, int[] diag,
                                  java.util.function.Predicate<Pos> keptAway) {
        List<Spot> all = new ArrayList<>();
        int from = Math.max(minDistance, 1);
        for (int d = from; d <= radius; d += RING_STEP) {
            for (int k = 0; k < DIRECTIONS; k++) {
                double a = 2 * Math.PI * k / DIRECTIONS;
                int x = near.x + (int) Math.round(d * Math.cos(a));
                int z = near.z + (int) Math.round(d * Math.sin(a));
                long dx = x - near.x, dz = z - near.z;
                long d2 = dx * dx + dz * dz;
                if (d2 < (long) minDistance * minDistance || d2 > (long) radius * radius) continue;
                int why = closed(g, x, z);
                if (why >= 0) {
                    diag[why]++;
                    continue;
                }
                Pos spot = new Pos(x, g.ground(x, z) + 1, z);
                if (keptAway.test(spot)) continue;
                if (reachable && !walkable(g, near, spot)) {
                    diag[4]++;
                    continue;
                }
                all.add(new Spot(spot, (int) Math.round(Math.sqrt((double) spot.dist2(near)))));
            }
        }
        all.sort((p, q) -> p.distance != q.distance ? Integer.compare(p.distance, q.distance) : p.pos.compareTo(q.pos));
        List<Spot> out = new ArrayList<>();
        for (Spot s : all) {
            if (out.size() >= limit) break;
            boolean apart = true;
            for (Spot o : out) {
                long dx = o.pos.x - s.pos.x, dz = o.pos.z - s.pos.z;
                if (dx * dx + dz * dz < (long) SPREAD * SPREAD) {
                    apart = false;
                    break;
                }
            }
            if (apart) out.add(s);
        }
        return out;
    }

    /** Open (nothing standing over the ground), dry and level with its four neighbours, within a block. */
    static boolean open(Ground g, int x, int z) {
        return closed(g, x, z) < 0;
    }

    /** -1 when open; else the {@link #diag} index of the reason. */
    static int closed(Ground g, int x, int z) {
        int h = g.ground(x, z);
        if (!known(h)) return 0;
        if (g.top(x, z) != h) return 1;
        if (g.wet(x, z)) return 2;
        int[][] n = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] o : n) {
            int hn = g.ground(x + o[0], z + o[1]);
            if (!known(hn)) return 0;
            if (Math.abs(hn - h) > 1) return 3;
            if (g.wet(x + o[0], z + o[1])) return 2;
        }
        return -1;
    }

    /**
     * A straight walk from {@code near} to {@code spot}, a column at a time: no climb over one block, no drop over
     * {@link #MAX_DROP}, no water, no column without a height. The start column's own height is where the player
     * stands (their feet less one when the column's unknown, or above them).
     */
    static boolean walkable(Ground g, Pos near, Pos spot) {
        int dx = spot.x - near.x, dz = spot.z - near.z;
        int n = Math.max(Math.abs(dx), Math.abs(dz));
        int prev = g.ground(near.x, near.z);
        if (!known(prev) || prev > near.y) prev = near.y - 1;
        for (int i = 1; i <= n; i++) {
            int x = near.x + (int) Math.round((double) dx * i / n);
            int z = near.z + (int) Math.round((double) dz * i / n);
            int h = g.ground(x, z);
            if (!known(h) || g.wet(x, z)) return false;
            // Getting out of where the player stands (a hollow, under an overhang: HM-D045 replay, feet at 122 with
            // the ground at 130 all round) is theirs: they got in. The step rules hold from a few columns out.
            if (i > LEAVING && (h - prev > 1 || prev - h > MAX_DROP)) return false;
            prev = h;
        }
        return true;
    }
}
