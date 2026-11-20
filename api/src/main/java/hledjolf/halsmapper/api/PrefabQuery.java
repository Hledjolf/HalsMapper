package hledjolf.halsmapper.api;

import java.util.List;

/** {@code findPrefabs}' query (contract §5). Defaults: radius 128 (max 512), limit 1 (1-20), minMatch 85. */
public record PrefabQuery(List<String> kinds, int radius, int limit, int minMatch) {
    public PrefabQuery {
        kinds = kinds == null ? List.of() : List.copyOf(kinds);
    }

    public static PrefabQuery of(List<String> kinds) {
        return new PrefabQuery(kinds, 128, 1, 85);
    }
}
