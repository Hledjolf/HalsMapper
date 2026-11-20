package halsmapper.core.describe;

import halsmapper.core.geom.Pos;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** What the describer needs beyond the node itself: the region's histogram, landmarks, spawners. */
public final class SiteContext {
    /** Exposed blocks in the surrounding region, by key (from the inventory). */
    public final Map<String, Integer> region = new HashMap<>();
    /** Block or prefab keys named by landmark sidecars (design README §7). They score highest. */
    public final Set<String> landmarks = new HashSet<>();
    /** Spawners near each node, by node id then spawner key. Used only when {@link #includeSpawners}. */
    public final Map<String, Map<String, Integer>> spawners = new HashMap<>();
    /** Operators and quests that ask: spawners become candidate facts. */
    public boolean includeSpawners;
    /** Optional: where a block key sits in a node's boundary, to name its wall. */
    public BlockLocator locator;

    /** Port: the middle of a node's exposed cells of one block key, or null. */
    public interface BlockLocator {
        Pos where(String nodeId, String blockKey);
    }

    public long regionTotal() {
        long t = 0;
        for (int v : region.values()) t += v;
        return t;
    }
}
