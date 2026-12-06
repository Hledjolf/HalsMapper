package halsmapper.core.path;

import halsmapper.core.geom.Compass;
import halsmapper.core.geom.Pos;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * A* over a {@link Network} (design V1.1 §3). Heuristic: straight-line distance between node positions.
 * Cost of an edge: length + climbCost x climb + dropCost x drop + swimCost x swim length; hazard edges are
 * skipped unless allowed. Drops are one-way, from their {@code from} (top) end. Ties break by node id, so the
 * same network always gives the same route.
 */
public final class PathFinder {
    private PathFinder() {}

    /** Port: a position to the node it belongs to (the adapter snaps to the nearest walkable cell first). */
    public interface Snapper {
        /** Null when nothing is near. */
        String snap(Pos p);
    }

    /** Where a route starts or ends: a node id, a position, or the nearest node of a type. */
    public static final class End {
        final String node;
        final Pos pos;
        final NodeType type;

        private End(String node, Pos pos, NodeType type) {
            this.node = node;
            this.pos = pos;
            this.type = type;
        }

        public static End node(String id) {
            return new End(id, null, null);
        }

        public static End pos(Pos p) {
            return new End(null, p, null);
        }

        /** The nearest node of a type to a position (straight-line; ties by id). */
        public static End nearest(NodeType type, Pos near) {
            return new End(null, near, type);
        }
    }

    /** Resolves an end to a node id, or null. */
    public static String resolve(Network net, End end, Snapper snapper) {
        if (end.node != null) return net.node(end.node) == null ? null : end.node;
        if (end.type != null) {
            Node n = nearest(net, end.pos, end.type);
            return n == null ? null : n.id;
        }
        if (snapper != null) {
            String id = snapper.snap(end.pos);
            if (id != null && net.node(id) != null) return id;
        }
        Node n = nearest(net, end.pos, null);
        return n == null ? null : n.id;
    }

    /**
     * Where a walk from a position toward {@code targetId} starts: a node from which the target can be walked to
     * under {@code opt}. Snapping to the nearest node of any kind isn't enough: on real terrain the nearest node
     * is often in another cave, with no way to the target, and the route then comes out empty.
     *
     * <ul>
     *   <li>If the nearest node (straight-line) can reach the target and is within {@link #STAND_IN} blocks,
     *       the start is inside it: that node.</li>
     *   <li>Otherwise, when the position stands above the best underground candidate by more than
     *       {@link #ABOVE} blocks (a start on the surface), the nearest cave mouth (entrance, or the surface
     *       stand-in outside one) by horizontal distance: the player walks there overland.</li>
     *   <li>Otherwise, when the position isn't above it by more than {@link #ABOVE}, the nearest node that can reach
     *       the target (straight-line). From the surface with no cave mouth that reaches the target: null, since the
     *       way down would be digging.</li>
     * </ul>
     * Null when nothing can reach the target. Ties break by id.
     */
    public static String snapStart(Network net, Pos p, String targetId, PathOptions opt) {
        if (net.node(targetId) == null) return null;
        java.util.Set<String> reach = reachingTo(net, targetId, opt);
        Node nearest = nearest(net, p, null);
        if (nearest != null && reach.contains(nearest.id) && nearest.pos.dist2(p) <= (long) STAND_IN * STAND_IN) return nearest.id;
        Node under = null, mouth = null;
        long underD = Long.MAX_VALUE, mouthD = Long.MAX_VALUE;
        for (Node n : net.nodes()) {
            if (!reach.contains(n.id)) continue;
            // The target always reaches itself: starting on it from afar would be a route of nothing (2026-11-17).
            if (n.id.equals(targetId)) continue;
            if (n.type == NodeType.ENTRANCE || n.type == NodeType.SURFACE) {
                long dx = n.pos.x - p.x, dz = n.pos.z - p.z, d = dx * dx + dz * dz;
                if (d < mouthD) {
                    mouth = n;
                    mouthD = d;
                }
            } else {
                long d = n.pos.dist2(p);
                if (d < underD) {
                    under = n;
                    underD = d;
                }
            }
        }
        if (mouth != null && (under == null || p.y > under.pos.y + ABOVE)) return mouth.id;
        // On the surface with no cave mouth leading to the target, the only way to the nodes below is digging: none
        // (2026-11-19 preflight: a checkpoint 25 blocks under the one before, reached only by digging down).
        if (under != null && p.y > under.pos.y + ABOVE) return null;
        if (under != null) return under.id;
        return mouth == null ? null : mouth.id;
    }

    /** {@link #snapStart}: a position this close to a node is inside it. */
    public static final int STAND_IN = 6;
    /** {@link #snapStart}: a start this far above the nearest underground node is on the surface. */
    public static final int ABOVE = 6;

    /** Every node from which {@code targetId} can be walked to under {@code opt} (the target included). */
    public static java.util.Set<String> reachingTo(Network net, String targetId, PathOptions opt) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<String> q = new java.util.ArrayDeque<>();
        seen.add(targetId);
        q.add(targetId);
        while (!q.isEmpty()) {
            String v = q.poll();
            for (Edge e : net.edgesAt(v)) {
                String u = e.other(v);
                if (seen.contains(u)) continue;
                // Can u walk to v along e? Forward when u is the edge's "from".
                if (Double.isInfinite(cost(e, e.from.equals(u), opt))) continue;
                seen.add(u);
                q.add(u);
            }
        }
        return seen;
    }

    /** Every node that can be walked to from {@code startId} under {@code opt} (the start included). */
    public static java.util.Set<String> reachableFrom(Network net, String startId, PathOptions opt) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<String> q = new java.util.ArrayDeque<>();
        seen.add(startId);
        q.add(startId);
        while (!q.isEmpty()) {
            String u = q.poll();
            for (Edge e : net.edgesAt(u)) {
                String v = e.other(u);
                if (seen.contains(v) || Double.isInfinite(cost(e, e.from.equals(u), opt))) continue;
                seen.add(v);
                q.add(v);
            }
        }
        return seen;
    }

    /** The nearest node to a position, of a type (null = any). Ties break by id. */
    public static Node nearest(Network net, Pos p, NodeType type) {
        Node best = null;
        long bestD = Long.MAX_VALUE;
        for (Node n : net.nodes()) {
            if (type != null && n.type != type) continue;
            long d = n.pos.dist2(p);
            if (d < bestD) {
                best = n;
                bestD = d;
            }
        }
        return best;
    }

    public static Route find(Network net, End from, End to, Snapper snapper, PathOptions opt) {
        String a = resolve(net, from, snapper);
        String b = resolve(net, to, snapper);
        if (a == null || b == null) return null;
        return find(net, a, b, opt);
    }

    /** The cheapest route between two node ids, or null when there is none. */
    public static Route find(Network net, String fromId, String toId, PathOptions opt) {
        Node goal = net.node(toId);
        if (net.node(fromId) == null || goal == null) return null;
        Map<String, Double> g = new HashMap<>();
        Map<String, String> cameBy = new HashMap<>();
        Map<String, String> cameFrom = new HashMap<>();
        PriorityQueue<Entry> open = new PriorityQueue<>();
        g.put(fromId, 0.0);
        open.add(new Entry(fromId, h(net.node(fromId), goal), 0.0));
        int expansions = 0;
        while (!open.isEmpty()) {
            Entry e = open.poll();
            Double best = g.get(e.node);
            if (best == null || e.g > best) continue;
            if (e.node.equals(toId)) return build(net, fromId, toId, cameFrom, cameBy, e.g);
            if (++expansions > opt.maxExpansions) return null;
            for (Edge edge : net.edgesAt(e.node)) {
                boolean forward = edge.from.equals(e.node);
                double c = cost(edge, forward, opt);
                if (Double.isInfinite(c)) continue;
                String next = edge.other(e.node);
                // The start's own back-link is never rewritten (QG-048: with free edges it could be, and the route's
                // back-links then looped forever while being built, running a server out of memory).
                if (next.equals(fromId)) continue;
                double ng = e.g + c;
                Double old = g.get(next);
                if (old == null || ng < old || (ng == old && cameBy.get(next) != null && edge.id.compareTo(cameBy.get(next)) < 0)) {
                    g.put(next, ng);
                    cameFrom.put(next, e.node);
                    cameBy.put(next, edge.id);
                    open.add(new Entry(next, ng + h(net.node(next), goal), ng));
                }
            }
        }
        return null;
    }

    private static double h(Node n, Node goal) {
        return Math.sqrt((double) n.pos.dist2(goal.pos));
    }

    /** The cost of walking an edge in one direction; infinity when it can't be walked that way. */
    public static double cost(Edge e, boolean forward, PathOptions opt) {
        if (e.kind.oneWay() && !forward) return Double.POSITIVE_INFINITY;
        if (e.hazard && !opt.allowHazard) return Double.POSITIVE_INFINITY;
        if (e.provisional && !opt.allowProvisional) return Double.POSITIVE_INFINITY;
        // A fall can't be walked back up (unless climbable), and a long one is refused going down (maxFall).
        if (e.kind != EdgeKind.CLIMB && e.biggestFall(!forward) > 0) return Double.POSITIVE_INFINITY;
        if (e.biggestFall(forward) > opt.maxFall) return Double.POSITIVE_INFINITY;
        int climb = forward ? e.climb : e.drop;
        int drop = forward ? e.drop : e.climb;
        double swim = isSwim(e) ? e.length : 0;
        // Never free: a contact opening is 0 blocks long, and zero-cost edges let equal-cost tie-breaks make the
        // back-links a cycle (QG-048). Half a pace keeps every route's cost strictly rising along it.
        return Math.max(MIN_EDGE_COST, e.length + opt.climbCost * climb + opt.dropCost * drop + opt.swimCost * swim);
    }

    /** The least an edge can cost: see {@link #cost}. */
    static final double MIN_EDGE_COST = 0.5;

    private static boolean isSwim(Edge e) {
        return e.kind == EdgeKind.SWIM || e.wet;
    }

    private static final class Entry implements Comparable<Entry> {
        final String node;
        final double f;
        final double g;

        Entry(String node, double f, double g) {
            this.node = node;
            this.f = f;
            this.g = g;
        }

        @Override
        public int compareTo(Entry o) {
            int c = Double.compare(f, o.f);
            if (c != 0) return c;
            return node.compareTo(o.node);
        }
    }

    private static Route build(Network net, String fromId, String toId, Map<String, String> cameFrom,
                               Map<String, String> cameBy, double cost) {
        List<String> nodes = new ArrayList<>();
        List<String> edges = new ArrayList<>();
        String cur = toId;
        nodes.add(cur);
        // A guard as well as the fix in find: a chain longer than the network can only be a cycle (QG-048).
        int limit = net.nodeCount() + 1;
        while (!cur.equals(fromId)) {
            edges.add(cameBy.get(cur));
            cur = cameFrom.get(cur);
            if (cur == null || nodes.size() > limit) return null;
            nodes.add(cur);
        }
        Collections.reverse(nodes);
        Collections.reverse(edges);
        Route r = new Route();
        r.cost = cost;
        r.nodes.addAll(nodes);
        r.edges.addAll(edges);
        List<List<Pos>> legs = new ArrayList<>();
        for (int i = 0; i < edges.size(); i++) {
            Edge e = net.edge(edges.get(i));
            boolean forward = e.from.equals(nodes.get(i));
            r.reversed.add(!forward);
            r.length += e.length;
            r.climb += forward ? e.climb : e.drop;
            r.drop += forward ? e.drop : e.climb;
            if (isSwim(e)) r.swimLength += e.length;
            if (e.provisional) r.provisional = true;
            legs.add(leg(net, e, forward));
        }
        for (String n : nodes) {
            if (net.node(n).provisional) r.provisional = true;
        }
        for (List<Pos> leg : legs) {
            for (Pos p : leg) {
                if (r.polyline.isEmpty() || !r.polyline.get(r.polyline.size() - 1).equals(p)) r.polyline.add(p);
            }
        }
        if (r.polyline.isEmpty()) r.polyline.add(net.node(fromId).pos);
        for (int i = 0; i < nodes.size(); i++) {
            int in = i == 0 ? -1 : arrival(legs.get(i - 1));
            int out = i == nodes.size() - 1 ? -1 : leaving(legs.get(i));
            r.steps.add(new Route.Step(nodes.get(i), i < edges.size() ? edges.get(i) : null, in, out));
        }
        return r;
    }

    /** The edge's points in walking order; its end nodes' positions when it has no polyline. */
    public static List<Pos> leg(Network net, Edge e, boolean forward) {
        List<Pos> pts = new ArrayList<>();
        if (e.polyline.size() >= 2) {
            pts.addAll(e.polyline);
        } else {
            pts.add(net.node(e.from).pos);
            pts.add(net.node(e.to).pos);
        }
        if (!forward) Collections.reverse(pts);
        return pts;
    }

    /** Heading leaving the first point: toward the first point that differs on the horizontal plane. */
    public static int leaving(List<Pos> pts) {
        Pos a = pts.get(0);
        for (int i = 1; i < pts.size(); i++) {
            Pos b = pts.get(i);
            if (b.x != a.x || b.z != a.z) return Compass.heading(b.x - a.x, b.z - a.z);
        }
        return -1;
    }

    /** Heading arriving at the last point. */
    public static int arrival(List<Pos> pts) {
        Pos b = pts.get(pts.size() - 1);
        for (int i = pts.size() - 2; i >= 0; i--) {
            Pos a = pts.get(i);
            if (b.x != a.x || b.z != a.z) return Compass.heading(b.x - a.x, b.z - a.z);
        }
        return -1;
    }
}
