package halsmapper.core.hunt;

import halsmapper.core.geom.Pos;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.path.PathFinder;
import halsmapper.core.path.PathOptions;
import halsmapper.core.path.Route;
import halsmapper.core.path.RouteShape;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Picks a treasure site and its checkpoints (design V1.2 §2.1, v2).
 *
 * <p><b>Site:</b> a chamber or dead end at the mode's straight-line distance from the start, not provisional, dry,
 * at least the mode's edges in from an entrance (and, for Hard, at its depth). For each, the route from the start:
 * overland to a cave mouth (horizontal distance; the overland legs' words come from the surface planner), then
 * underground on foot (no swimming, no hazards). A candidate is kept only if that route is <b>outward</b>
 * ({@link RouteShape#outward}) and its total length is within the mode's paces. Of those, the longest route wins,
 * ties by node id. Easy with no cave that fits takes a cave mouth on the surface at its distance instead.
 *
 * <p><b>Checkpoints:</b> the route's nodes that set a new record distance from the start by the mode's step and are
 * worth naming (entrances, chambers, surface stand-ins, junctions whose exits differ in what lines them), thinned
 * evenly to the mode's maximum ({@link RouteShape#thin}). Short of the minimum, any junction may count, then half
 * the step.
 *
 * <p>{@link Picker} does this a candidate per grain, so no step runs long on the game thread.
 */
public final class SitePicker {
    private SitePicker() {}

    /** The pick: the entrance the underground route starts at, the site, the route, the overland walk to it. */
    public static final class Pick {
        public final Node entrance;
        public final Node site;
        public final Route route;
        /** Blocks walked overland from the start to the cave mouth (horizontal). */
        public final int overland;
        /** Overland plus underground, in paces. */
        public final int total;
        /** Indices into {@link #route}'s nodes chosen as checkpoints, in order (the site excluded). */
        public final List<Integer> checkpoints = new ArrayList<>();
        /** Comes back over its own way (RouteShape#retraces), overland walk included: kept only when nothing better. */
        boolean retraces;
        /** Heads outward from the cave mouth (each node farther from the mouth, within the slack). */
        boolean outwardFromMouth = true;

        Pick(Node entrance, Node site, Route route, int overland) {
            this.entrance = entrance;
            this.site = site;
            this.route = route;
            this.overland = overland;
            this.total = overland + route.length;
        }
    }

    /** A mode's distances after clamping to the area the hunt may use. */
    public static final class Limits {
        public final int minDistance;
        public final int maxDistance;
        /** Null when nothing was clamped; else what was, for the operator. */
        public final String clamped;

        Limits(int min, int max, String clamped) {
            this.minDistance = min;
            this.maxDistance = max;
            this.clamped = clamped;
        }
    }

    /**
     * Clamps a mode's distances to {@code area} (the survey's area cap, HM-012): the maximum to the area, and the
     * minimum to at most two thirds of that, so a far mode degrades to "as far as the area allows" rather than
     * failing.
     */
    public static Limits limits(HuntSettings.ModeRule rule, int area) {
        if (rule.maxDistance <= area) return new Limits(rule.minDistance, rule.maxDistance, null);
        int max = area;
        int min = Math.min(rule.minDistance, max * 2 / 3);
        return new Limits(min, max, "distance " + rule.minDistance + "-" + rule.maxDistance + " clamped to " + min + "-" + max
            + " blocks (the hunt's area)");
    }

    /** One-shot: runs a {@link Picker} to the end. Null when nothing fits. */
    public static Pick pick(Network net, Pos start, HuntSettings.ModeRule rule, Limits limits) {
        Picker p = new Picker(net, start, rule, limits);
        while (!p.finished()) p.next();
        return p.result();
    }

    /** The search, one candidate per grain. */
    public static final class Picker implements Stepper {
        private final Network net;
        private final Pos start;
        private final HuntSettings.ModeRule rule;
        private final Limits limits;
        private final List<Node> entrances = new ArrayList<>();
        private final Map<String, Integer> fromEntrance;
        private final List<Node> caves = new ArrayList<>();
        private final List<Node> mouths = new ArrayList<>();
        private final PathOptions foot = PathOptions.defaults();
        private int next;
        private boolean mouthPhase;
        private Pick best;
        private boolean done;
        /**
         * The site was fixed by the caller (a quest that chose its route, HM-D031): its choice wins over the mode's
         * distance, edge and depth rules. Only a route on foot is still needed; the placement spot's rules (reachable,
         * never a ledge, Easy in sight) are the placer's, and fail the start there.
         */
        private final boolean fixed;

        public Picker(Network net, Pos start, HuntSettings.ModeRule rule, Limits limits) {
            this(net, start, rule, limits, java.util.Set.of());
        }

        /** As above, never picking a site in {@code excluded} (sites with no reachable spot for the chest). */
        public Picker(Network net, Pos start, HuntSettings.ModeRule rule, Limits limits, java.util.Set<String> excluded) {
            this(net, start, rule, limits, excluded, null);
        }

        /** As above, and when {@code only} is set, that node is the only site considered (distances aside). */
        public Picker(Network net, Pos start, HuntSettings.ModeRule rule, Limits limits, java.util.Set<String> excluded, String only) {
            this.fixed = only != null;
            this.net = net;
            this.start = start;
            this.rule = rule;
            this.limits = limits;
            foot.allowHazard = false;
            // A hunt's way in never asks for a fall of more than 5 blocks (playtest 2026-11-16: 9 and 12).
            foot.maxFall = 5;
            foot.allowProvisional = false;
            this.fromEntrance = entranceDistances(net);
            for (Node n : net.nodes()) {
                if (n.provisional) continue;
                if (n.type == NodeType.ENTRANCE) {
                    entrances.add(n);
                    if (inRange(n)) mouths.add(n);
                }
                if (only != null) {
                    if (n.id.equals(only) && !excluded.contains(n.id)) caves.add(n);
                    continue;
                }
                if ((n.type == NodeType.CHAMBER || n.type == NodeType.DEAD_END) && n.fluids.isEmpty() && inRange(n)
                    && !excluded.contains(n.id)) caves.add(n);
            }
            entrances.sort((a, b) -> {
                int c = Long.compare(flat(mouth(a)), flat(mouth(b)));
                return c != 0 ? c : a.id.compareTo(b.id);
            });
        }

        private boolean inRange(Node n) {
            int d = RouteShape.spot(n).distance(start);
            return d >= limits.minDistance && d <= limits.maxDistance;
        }

        private long flat(Pos p) {
            long dx = p.x - start.x, dz = p.z - start.z;
            return dx * dx + dz * dz;
        }

        /** Where a cave mouth is walked to overland: the surface stand-in outside it, or the entrance itself. */
        Pos mouth(Node entrance) {
            for (Edge e : net.edgesAt(entrance.id)) {
                Node o = net.node(e.other(entrance.id));
                if (o != null && o.type == NodeType.SURFACE) return RouteShape.spot(o);
            }
            return RouteShape.spot(entrance);
        }

        public boolean finished() {
            return done;
        }

        public Pick result() {
            return best;
        }

        @Override
        public Status step(Slice slice) {
            while (!done && !slice.expired()) next();
            slice.progress(next, caves.size() + mouths.size());
            return done ? Status.DONE : Status.CONTINUE;
        }

        /** One candidate. */
        void next() {
            if (!mouthPhase) {
                if (next < caves.size()) {
                    tryCave(caves.get(next++));
                    return;
                }
                if (best != null || !rule.caveOptional) {
                    finish();
                    return;
                }
                mouthPhase = true;
                next = 0;
            }
            if (next < mouths.size()) {
                tryMouth(mouths.get(next++));
                return;
            }
            finish();
        }

        private void finish() {
            if (best != null) best.checkpoints.addAll(checkpoints(net, start, best, rule));
            done = true;
        }

        private void tryCave(Node n) {
            if (!fixed) {
                if (rule.depthMin >= 0 && n.depth < rule.depthMin) return;
                if (rule.depthMax >= 0 && n.depth > rule.depthMax) return;
                Integer e = fromEntrance.get(n.id);
                if (e == null || e < rule.minEdges) return;
            }
            for (Node ent : entrances) {
                Pos m = mouth(ent);
                int overland = (int) Math.round(Math.sqrt((double) flat(m)));
                if (!fixed && overland > rule.maxPaces) break;
                Route r = PathFinder.find(net, ent.id, n.id, foot);
                if (r == null || !onFoot(net, r)) continue;
                if (!fixed && overland + r.length > rule.maxPaces) continue;
                // HM-D050: "outward" is no retracing, a preference, not a refusal. The old straight-line test from the
                // start refused routes whose cave mouth lies farther out than the treasure; it survives only as a
                // preference, counted from the mouth onward.
                Pick p = new Pick(ent, n, r, overland);
                List<Pos> walk = new ArrayList<>();
                walk.add(start);
                walk.add(m);
                walk.addAll(r.polyline);
                p.retraces = RouteShape.retraces(walk);
                p.outwardFromMouth = RouteShape.outward(fromMouth(m, r), RouteShape.OUTWARD_SLACK);
                consider(p);
                if (!p.retraces && p.outwardFromMouth) return;
            }
        }

        private void tryMouth(Node ent) {
            Pos m = mouth(ent);
            int overland = (int) Math.round(Math.sqrt((double) flat(m)));
            if (overland > rule.maxPaces) return;
            Route r = new Route();
            r.nodes.add(ent.id);
            consider(new Pick(ent, ent, r, overland));
        }

        /** Best first: doesn't retrace, then heads outward from the mouth, then the longest, then by id. */
        private void consider(Pick p) {
            if (best == null) {
                best = p;
                return;
            }
            if (p.retraces != best.retraces) {
                if (!p.retraces) best = p;
                return;
            }
            if (p.outwardFromMouth != best.outwardFromMouth) {
                if (p.outwardFromMouth) best = p;
                return;
            }
            if (p.total > best.total || (p.total == best.total && p.site.id.compareTo(best.site.id) < 0)) best = p;
        }

        /** Each route node's straight-line distance from the cave mouth. */
        private int[] fromMouth(Pos mouth, Route r) {
            int[] d = new int[r.nodes.size()];
            for (int i = 0; i < d.length; i++) d[i] = RouteShape.spot(net.node(r.nodes.get(i))).distance(mouth);
            return d;
        }
    }

    /**
     * The checkpoints of a pick (indices into its route's nodes, the site excluded), per §2.1: record distances by
     * the mode's step, worth naming, thinned evenly to the maximum; short of the minimum, any junction may count,
     * then half the step.
     */
    public static List<Integer> checkpoints(Network net, Pos start, Pick p, HuntSettings.ModeRule rule) {
        List<Integer> out = pickCheckpoints(net, start, p.route, rule.recordStep, false);
        if (out.size() < rule.checkpointsMin) out = longer(out, pickCheckpoints(net, start, p.route, rule.recordStep, true));
        if (out.size() < rule.checkpointsMin) out = longer(out, pickCheckpoints(net, start, p.route, Math.max(1, rule.recordStep / 2), true));
        if (out.size() > rule.checkpointsMax) {
            int[] d = new int[p.route.nodes.size()];
            for (int i = 0; i < d.length; i++) d[i] = RouteShape.spot(net.node(p.route.nodes.get(i))).distance(start);
            out = RouteShape.thin(out, d, rule.checkpointsMax);
        }
        if (rule.maxGap > 0) out = fillGaps(net, p.route, out, rule.maxGap);
        return out;
    }

    /**
     * Adds checkpoints where two are more than {@code maxGap} paces apart along the route (from the entrance to the
     * first, between each pair, and from the last to the site): the route node nearest the middle of the stretch, again
     * until no stretch is too long or no node is left in it. Easy only (2026-11-15).
     */
    public static List<Integer> fillGaps(Network net, Route r, List<Integer> cps, int maxGap) {
        int n = r.nodes.size();
        int[] at = new int[n];
        for (int i = 1; i < n; i++) {
            Edge e = net.edge(r.edges.get(i - 1));
            at[i] = at[i - 1] + (e == null ? 0 : Math.max(1, e.length));
        }
        java.util.TreeSet<Integer> set = new java.util.TreeSet<>(cps);
        boolean added = true;
        while (added) {
            added = false;
            List<Integer> bounds = new ArrayList<>();
            bounds.add(0);
            bounds.addAll(set);
            bounds.add(n - 1);
            for (int k = 0; k + 1 < bounds.size(); k++) {
                int a = bounds.get(k), b = bounds.get(k + 1);
                if (at[b] - at[a] <= maxGap || b - a < 2) continue;
                int mid = (at[a] + at[b]) / 2, best = -1;
                for (int i = a + 1; i < b; i++) {
                    if (best < 0 || Math.abs(at[i] - mid) < Math.abs(at[best] - mid)) best = i;
                }
                if (best > 0 && set.add(best)) added = true;
            }
        }
        return new ArrayList<>(set);
    }

    private static List<Integer> longer(List<Integer> a, List<Integer> b) {
        return b.size() > a.size() ? b : a;
    }

    private static List<Integer> pickCheckpoints(Network net, Pos start, Route r, int step, boolean anyJunction) {
        List<Integer> out = new ArrayList<>();
        int last = 0;
        for (int i = 0; i < r.nodes.size() - 1; i++) {
            Node n = net.node(r.nodes.get(i));
            int d = RouteShape.spot(n).distance(start);
            if (d < last + step) continue;
            if (!worthNaming(net, n, anyJunction)) continue;
            out.add(i);
            last = d;
        }
        return out;
    }

    /** §2.1: an entrance, a chamber, a surface stand-in, or a junction with a landmark (an exit lined unlike the others). */
    static boolean worthNaming(Network net, Node n, boolean anyJunction) {
        switch (n.type) {
            case ENTRANCE:
            case CHAMBER:
            case SURFACE:
            case RAVINE:
            case ROOM:
                return true;
            case JUNCTION:
                return anyJunction || hasLandmark(net, n);
            default:
                return false;
        }
    }

    /** A junction is a landmark when one of its exits is lined with a block none of its other exits has. */
    static boolean hasLandmark(Network net, Node n) {
        List<Edge> exits = net.edgesAt(n.id);
        for (Edge e : exits) {
            for (String key : e.boundary.keySet()) {
                boolean unique = true;
                for (Edge o : exits) {
                    if (o != e && o.boundary.containsKey(key)) {
                        unique = false;
                        break;
                    }
                }
                if (unique) return true;
            }
        }
        return false;
    }

    private static boolean onFoot(Network net, Route r) {
        if (r.swimLength > 0) return false;
        for (String id : r.edges) {
            Edge e = net.edge(id);
            if (e.kind == EdgeKind.SWIM || e.hazard || e.wet) return false;
        }
        return true;
    }

    /** Edges from the nearest entrance (breadth-first from every entrance), not through surface stand-ins. */
    public static Map<String, Integer> entranceDistances(Network net) {
        Map<String, Integer> dist = new HashMap<>();
        ArrayDeque<String> q = new ArrayDeque<>();
        for (Node n : net.nodes()) {
            if (n.type == NodeType.ENTRANCE) {
                dist.put(n.id, 0);
                q.add(n.id);
            }
        }
        while (!q.isEmpty()) {
            String id = q.poll();
            int d = dist.get(id);
            for (Edge e : net.edgesAt(id)) {
                String o = e.other(id);
                Node on = net.node(o);
                if (on == null || on.type == NodeType.SURFACE || dist.containsKey(o)) continue;
                dist.put(o, d + 1);
                q.add(o);
            }
        }
        return dist;
    }
}
