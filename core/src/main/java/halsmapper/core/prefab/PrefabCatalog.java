package halsmapper.core.prefab;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Port: the server's world-generation prefabs (design README §5, {@code PrefabCatalog}). The adapter fills it
 * at server start from the game's prefab store; it's never shipped and never written to disk (decision 7).
 *
 * <p>A prefab may have several palettes (zones that swap materials, probe P7b): each palette is its own block
 * list, and gets its own signatures. Most prefabs have one.
 */
public final class PrefabCatalog {
    private final TreeMap<String, List<PrefabBlocks>> prefabs = new TreeMap<>();

    /** Adds a prefab's block list, or another palette of a prefab already present. */
    public PrefabCatalog add(PrefabBlocks blocks) {
        prefabs.computeIfAbsent(blocks.name, k -> new ArrayList<>()).add(blocks);
        return this;
    }

    /** Every prefab name, sorted. */
    public List<String> names() {
        return new ArrayList<>(prefabs.keySet());
    }

    /** The palettes of one prefab (usually one); empty when unknown. */
    public List<PrefabBlocks> palettes(String name) {
        List<PrefabBlocks> l = prefabs.get(name);
        return l == null ? Collections.<PrefabBlocks>emptyList() : Collections.unmodifiableList(l);
    }

    public int size() {
        return prefabs.size();
    }

    /** For callers that want everything in name order. */
    public Map<String, List<PrefabBlocks>> all() {
        return Collections.unmodifiableMap(prefabs);
    }
}
