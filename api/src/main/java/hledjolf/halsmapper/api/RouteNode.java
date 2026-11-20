package hledjolf.halsmapper.api;

/**
 * One node of a {@code findRoute} result (contract §6a). {@code pos}: a floor spot. {@code kind}: the node's type
 * ({@code chamber}, {@code entrance} ...), or {@code landmark} and {@code surface} overland. {@code overland}: the leg
 * leading to this node is above ground. {@code distanceFromStart}: straight-line, whole blocks.
 */
public record RouteNode(Pos pos, SiteRef site, String kind, boolean overland, int distanceFromStart) {}
