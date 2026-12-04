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
    /**
     * With no region histogram, ores still count as distinctive ("Describe here" on unsurveyed ground). Off for route and
     * hunt words, which name no block without a region.
     */
    public boolean oresWithoutRegion;
    /** Optional: where a block key sits in a node's boundary, to name its wall. */
    public BlockLocator locator;
    /**
     * Optional: the network the described nodes are in. With it, a fact the node's neighbours share (within one edge)
     * scores less (V1.1 §4.1, "Different from its neighbours"). Without it, every fact scores as if unshared.
     */
    public halsmapper.core.network.Network network;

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
