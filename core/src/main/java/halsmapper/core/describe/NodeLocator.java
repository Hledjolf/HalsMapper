package halsmapper.core.describe;

import halsmapper.core.geom.Pos;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.path.PathFinder;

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
}
