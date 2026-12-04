package halsmapper.core.describe;

import halsmapper.core.geom.Pos;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.path.PathFinder;
import halsmapper.core.space.FloodFill;

/**
 * The finders' "Where" column (design V1.1 §5): the nearest node to a finder hit, and a short phrase for it
 * ("in the chamber with a pool of water"). The {@code in <node type>} filter is {@link #inType}.
 */
public final class NodeLocator {
    private NodeLocator() {}

    public static final class Where {
        public final Node node;
        public final String phrase;
        public final int distance;

        Where(Node node, String phrase, int distance) {
            this.node = node;
            this.phrase = phrase;
            this.distance = distance;
        }
    }

    /** Nearest node (of a type, or any when null), with its phrase; null when the network has none. */
    public static Where where(Network net, Pos hit, NodeType type, SiteDescriber describer, SiteContext ctx) {
        Node n = PathFinder.nearest(net, hit, type);
        if (n == null) return null;
        return new Where(n, describer.where(n, ctx), n.pos.distance(hit));
    }

    /** The finder filter: true when the hit's nearest node (of any type) is of the given type and within reach. */
    public static boolean inType(Network net, Pos hit, NodeType type, int maxDistance) {
        Node n = PathFinder.nearest(net, hit, null);
        return n != null && n.type == type && n.pos.distance(hit) <= maxDistance;
    }

    /** A position's own place: the node it's in, or the passage it's on. Exactly one is set. */
    public static final class Place {
        public final Node node;
        public final Edge edge;

        Place(Node node, Edge edge) {
            this.node = node;
            this.edge = edge;
        }
    }

    /**
     * The node or passage a position is in, or null when it's in neither ({@code /hm describe}, HM-D070). {@code fill}
     * is the open space around the position: a place counts only when it's joined to the position by open space, so a
     * cave underfoot or behind a wall never does. Under the open sky only ravines and rooms count.
     */
    public static Place at(Network net, Pos p, FloodFill.Result fill, boolean sky) {
        Node best = null;
        long bestD = Long.MAX_VALUE;
        for (Node n : net.nodes()) {
            if (n.type == NodeType.SURFACE || n.bounds.isEmpty()) continue;
            if (sky && n.type != NodeType.RAVINE && n.type != NodeType.ROOM) continue;
            if (p.x < n.bounds.minX - 1 || p.x > n.bounds.maxX + 1 || p.y < n.bounds.minY - 1 || p.y > n.bounds.maxY + 1
                || p.z < n.bounds.minZ - 1 || p.z > n.bounds.maxZ + 1) continue;
            if (!joined(fill, n.pos) && (n.floor == null || !joined(fill, n.floor))) continue;
            long d = n.pos.dist2(p);
            if (d < bestD) {
                best = n;
                bestD = d;
            }
        }
        if (best != null) return new Place(best, null);
        if (sky) return null;
        Edge on = null;
        for (Edge e : net.edges()) {
            if (e.kind != EdgeKind.TUNNEL && e.kind != EdgeKind.WIDE_TUNNEL && e.kind != EdgeKind.CRAWL
                && e.kind != EdgeKind.CORRIDOR && e.kind != EdgeKind.CLIMB && e.kind != EdgeKind.SWIM) continue;
            long reach = e.widthMean / 2 + 3; // the polyline has a point every 4 blocks
            for (Pos q : e.polyline) {
                long d = q.dist2(p);
                if (d > reach * reach || d >= bestD || !joined(fill, q)) continue;
                on = e;
                bestD = d;
            }
        }
        return on == null ? null : new Place(null, on);
    }

    /** In the filled space, or further off than the fill looked (a huge chamber's middle). */
    private static boolean joined(FloodFill.Result fill, Pos p) {
        if (fill.contains(p.x, p.y, p.z)) return true;
        int far = Math.max(Math.abs(p.x - fill.start.x), Math.max(Math.abs(p.y - fill.start.y), Math.abs(p.z - fill.start.z)));
        return far > new FloodFill.Options().maxDistance || fill.truncated;
    }
}
