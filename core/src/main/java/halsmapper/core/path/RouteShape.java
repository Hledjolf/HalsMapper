package halsmapper.core.path;

import halsmapper.core.geom.Pos;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;

import java.util.ArrayList;
import java.util.List;

/**
 * The shape of a route from its start (design V1.2 §2.1, contract §6a): whether it's <b>outward</b> (the
 * straight-line distance from the start never falls more than {@link #OUTWARD_SLACK} blocks below its best so
 * far), and which nodes are <b>record</b> checkpoints (a new record distance by at least {@link #RECORD_STEP}).
 * Shared by {@code findRoute} and the Treasure Hunt.
 */
public final class RouteShape {
    private RouteShape() {}

    public static final int OUTWARD_SLACK = 8;
    public static final int RECORD_STEP = 16;

    /** Where a player stands at a node: its floor spot, or its position. */
    public static Pos spot(Node n) {
        return n.floor != null ? n.floor : n.pos;
    }

    /** Each route node's straight-line distance from {@code start}, in whole blocks, in route order. */
    public static int[] distances(Network net, Route r, Pos start) {
        int[] d = new int[r.nodes.size()];
        for (int i = 0; i < d.length; i++) d[i] = spot(net.node(r.nodes.get(i))).distance(start);
        return d;
    }

    /** True when the distances never fall more than {@code slack} below their best so far. */
    public static boolean outward(int[] d, int slack) {
        int best = 0;
        for (int v : d) {
            if (v < best - slack) return false;
            if (v > best) best = v;
        }
        return true;
    }

    /** {@link #retraces}: how close (3D, blocks) counts as walking back over a stretch. */
    public static final int RETRACE_NEAR = 4;
    /** {@link #retraces}: a stretch counts once it was walked this many paces before. */
    public static final int RETRACE_AFTER = 24;

    /**
     * {@code outward} as redefined 2026-11-18 (HM-D050; contract §6a, V1.2 §2.1): the route <b>retraces</b> when it
     * comes back within {@link #RETRACE_NEAR} blocks (3D) of a point it passed more than {@link #RETRACE_AFTER} paces
     * earlier. The polyline is walked in order; its points are spread at most 2 blocks apart first, so a long straight
     * stretch can't slip between two points. A tunnel passing under the way you came, more than 4 blocks down, isn't
     * retracing.
     */
    public static boolean retraces(List<Pos> polyline) {
        List<Pos> pts = densify(polyline, 2);
        int n = pts.size();
        double[] at = new double[n];
        for (int i = 1; i < n; i++) at[i] = at[i - 1] + Math.sqrt((double) pts.get(i).dist2(pts.get(i - 1)));
        long near2 = (long) RETRACE_NEAR * RETRACE_NEAR;
        for (int i = 0; i < n; i++) {
            Pos p = pts.get(i);
            for (int j = 0; j < i && at[i] - at[j] > RETRACE_AFTER; j++) {
                if (p.dist2(pts.get(j)) <= near2) return true;
            }
        }
        return false;
    }

    /** The polyline with points added so no two in a row are more than {@code step} blocks apart. */
    public static List<Pos> densify(List<Pos> pts, int step) {
        List<Pos> out = new ArrayList<>();
        for (int i = 0; i < pts.size(); i++) {
            Pos b = pts.get(i);
            if (i > 0) {
                Pos a = pts.get(i - 1);
                double d = Math.sqrt((double) a.dist2(b));
                int k = (int) Math.ceil(d / step);
                for (int t = 1; t < k; t++) {
                    out.add(new Pos(a.x + (int) Math.round((double) (b.x - a.x) * t / k),
                        a.y + (int) Math.round((double) (b.y - a.y) * t / k), a.z + (int) Math.round((double) (b.z - a.z) * t / k)));
                }
            }
            out.add(b);
        }
        return out;
    }

    /** Indices (after the first) that set a new record distance by at least {@code step} over the last record. */
    public static List<Integer> records(int[] d, int step) {
        List<Integer> out = new ArrayList<>();
        int last = 0;
        for (int i = 1; i < d.length; i++) {
            if (d[i] >= last + step) {
                out.add(i);
                last = d[i];
            }
        }
        return out;
    }

    /**
     * Thins record indices to {@code n}, evenly spaced by distance: for each of n targets (the farthest record's
     * distance times k/n), the unpicked record nearest it. The farthest record is always kept. Order is kept.
     */
    public static List<Integer> thin(List<Integer> records, int[] d, int n) {
        if (n <= 0 || records.size() <= n) return new ArrayList<>(records);
        int far = d[records.get(records.size() - 1)];
        List<Integer> picked = new ArrayList<>();
        for (int k = 1; k <= n; k++) {
            int target = (int) ((long) far * k / n);
            int best = -1;
            for (int idx : records) {
                if (picked.contains(idx)) continue;
                if (best < 0 || Math.abs(d[idx] - target) < Math.abs(d[best] - target)) best = idx;
            }
            if (best >= 0) picked.add(best);
        }
        int last = records.get(records.size() - 1);
        if (!picked.contains(last)) {
            picked.remove(picked.size() - 1);
            picked.add(last);
        }
        picked.sort(null);
        return picked;
    }
}
