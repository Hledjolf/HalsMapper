package hledjolf.halsmapper.api;

/** One {@code findPrefabs} result, a whole feature (contract §5). */
public record PrefabResult(String family, String prefab, Pos pos, Pos boundsMin, Pos boundsMax, int rotation,
                           int match, int pieces) {}
