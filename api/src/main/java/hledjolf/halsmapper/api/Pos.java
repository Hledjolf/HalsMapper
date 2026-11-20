package hledjolf.halsmapper.api;

/** Whole block coordinates in a named world (contract §1.3). */
public record Pos(String world, int x, int y, int z) {}
