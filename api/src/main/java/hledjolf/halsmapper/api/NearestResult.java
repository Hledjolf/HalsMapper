package hledjolf.halsmapper.api;

/**
 * One {@code findNearest} result (contract §5a). {@code pos}: the found thing (a vein's nearest block, a pool's
 * surface cell, a mob, a spawner). {@code standAt}: an open, floored cell next to it, or null when none is within 3
 * blocks. {@code ref}: the game id found. {@code count}: the vein's or group's size. {@code site}: the nearest node,
 * or null when none is known nearby.
 */
public record NearestResult(String kind, Pos pos, Pos standAt, String ref, int count, SiteRef site, int distance) {}
