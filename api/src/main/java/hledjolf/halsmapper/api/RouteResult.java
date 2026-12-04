package hledjolf.halsmapper.api;

import java.util.List;

/**
 * A {@code findRoute} result (contract §6a): totals in paces and blocks, and the nodes from start to end.
 * {@code length} includes the overland walk to the route's first node (0.6, amended 2026-11-18). {@code retraces} is
 * true when the route comes back within 4 blocks of a stretch it walked more than 24 paces earlier: answered only
 * with {@code outward: "prefer"} (or {@code false}, where it's never tested and always false).
 *
 * <p>{@code trail} (1.1): the route as points to light, from {@code from} to the last node, each a block a player can
 * stand on: at most 6 blocks apart along the route, and one at every bend over 30 degrees, underground and overland
 * alike. Hal's Mapper draws nothing for it. Empty from a 1.0 install ({@link Capabilities#routeTrail()} false).
 */
public record RouteResult(int length, int climb, int drop, List<RouteNode> nodes, boolean retraces, List<Pos> trail) {
    public RouteResult {
        nodes = List.copyOf(nodes);
        trail = trail == null ? List.of() : List.copyOf(trail);
    }

    /** As in 1.0: no {@code trail}. */
    public RouteResult(int length, int climb, int drop, List<RouteNode> nodes, boolean retraces) {
        this(length, climb, drop, nodes, retraces, List.of());
    }

    /** As before 0.6's amendment: {@code retraces} false. */
    public RouteResult(int length, int climb, int drop, List<RouteNode> nodes) {
        this(length, climb, drop, nodes, false);
    }
}
