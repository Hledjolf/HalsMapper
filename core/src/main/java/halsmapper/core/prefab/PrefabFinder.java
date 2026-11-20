package halsmapper.core.prefab;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;

/**
 * The PrefabFinder over cached hits (V1.0 §3, contract §5): features of the asked kinds, nearest first.
 *
 * <p>The hits come from the chunk records in the query's area (tiers 1-3, combined by {@link Hits#combine}).
 * Pieces under {@code minMatch} are dropped before pieces merge into features; families switched off are never
 * answered. A feature's distance is from {@code near} to the nearest point of its bounds. Its {@code pos} is a
 * floor spot (an open cell with an open cell above and a movement-blocking cell below) near that point, found
 * through the world view; when there's none within {@link #FLOOR_SEARCH} blocks, the nearest point itself,
 * with {@link Result#onFloor} false.
 */
public final class PrefabFinder {
    private PrefabFinder() {}

    public static final int FLOOR_SEARCH = 6;

    /** One answer (contract §5's result shape). */
    public static final class Result {
        public final String family;
        /** The largest piece's name. */
        public final String prefab;
        public final Pos pos;
        public final boolean onFloor;
        public final Box bounds;
        public final int rotation;
        public final int match;
        public final int pieces;
        /** Straight-line, from {@code near} to the bounds, whole blocks. */
        public final int distance;
        public final PrefabFeature feature;

        Result(PrefabFeature f, Pos pos, boolean onFloor, int distance) {
            this.family = f.family;
            this.prefab = f.largest.prefab;
            this.pos = pos;
            this.onFloor = onFloor;
            this.bounds = f.bounds;
            this.rotation = f.largest.rotation;
            this.match = f.match;
            this.pieces = f.pieceCount();
            this.distance = distance;
            this.feature = f;
        }
    }

    /** Runs a checked query (see {@link PrefabQuery#check}). Empty means none. */
    public static List<Result> find(List<PrefabHit> hits, Families families, WorldView view, PrefabQuery q) {
        List<PrefabHit> usable = new ArrayList<>();
        for (PrefabHit h : hits) {
            if (h.prefab == null || h.match < q.minMatch) continue;
            if (!families.enabled(h.prefab)) continue;
            usable.add(h);
        }
        List<Result> out = new ArrayList<>();
        long r2 = (long) q.radius * q.radius;
        for (PrefabFeature f : Features.merge(usable)) {
            if (!q.covers(f)) continue;
            Pos edge = nearestPoint(f.bounds, q.near);
            long d2 = edge.dist2(q.near);
            if (d2 > r2) continue;
            Pos floor = view == null ? null : floorNear(view, edge, q.near);
            out.add(new Result(f, floor == null ? edge : floor, floor != null, (int) Math.round(Math.sqrt((double) d2))));
        }
        out.sort((a, b) -> {
            if (a.distance != b.distance) return Integer.compare(a.distance, b.distance);
            int c = a.family.compareTo(b.family);
            return c != 0 ? c : a.bounds.min().compareTo(b.bounds.min());
        });
        return out.size() > q.limit ? new ArrayList<>(out.subList(0, q.limit)) : out;
    }

    /** The point of the box nearest p. */
    public static Pos nearestPoint(Box b, Pos p) {
        return new Pos(clamp(p.x, b.minX, b.maxX), clamp(p.y, b.minY, b.maxY), clamp(p.z, b.minZ, b.maxZ));
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /**
     * The floor spot nearest {@code at} within {@link #FLOOR_SEARCH} blocks (ties: nearer {@code near}, then
     * position order); null when there's none.
     */
    public static Pos floorNear(WorldView view, Pos at, Pos near) {
        Pos best = null;
        long bestD = Long.MAX_VALUE, bestN = Long.MAX_VALUE;
        int r = FLOOR_SEARCH;
        for (int y = at.y - r; y <= at.y + r; y++) {
            for (int z = at.z - r; z <= at.z + r; z++) {
                for (int x = at.x - r; x <= at.x + r; x++) {
                    if (!view.isOpen(x, y, z) || !view.isOpen(x, y + 1, z) || !view.isFilled(x, y - 1, z)) continue;
                    Pos p = new Pos(x, y, z);
                    long d = p.dist2(at), n = p.dist2(near);
                    if (d < bestD || (d == bestD && (n < bestN || (n == bestN && p.compareTo(best) < 0)))) {
                        best = p;
                        bestD = d;
                        bestN = n;
                    }
                }
            }
        }
        return best;
    }
}
