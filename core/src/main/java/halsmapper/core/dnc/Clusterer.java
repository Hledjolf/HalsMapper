package halsmapper.core.dnc;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.work.Slice;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Groups a change set's cells into clusters (V1.0 §6.3): 26-connected, across section and chunk borders,
 * placed and replaced together, removed separately, fluids on their own. Resumable: it checks the slice every
 * {@code grain} cells. Output order is deterministic (seeds in y, z, x order).
 */
public final class Clusterer {
    private final ChangeSet changes;
    private final BlockTable blocks;
    private final NameTable fluids;
    private final int grain;
    private List<ChangeSet.Change> order;
    private final Map<Long, Integer> indexOf = new HashMap<>();
    private boolean[] seen;
    private int next;
    private final List<Cluster> clusters = new ArrayList<>();

    public Clusterer(ChangeSet changes, BlockTable blocks, NameTable fluids, int grain) {
        this.changes = changes;
        this.blocks = blocks;
        this.fluids = fluids;
        this.grain = Math.max(1, grain);
    }

    /** Clusters everything at once. */
    public static List<Cluster> all(ChangeSet changes, BlockTable blocks, NameTable fluids) {
        Clusterer c = new Clusterer(changes, blocks, fluids, Integer.MAX_VALUE);
        while (!c.step(null)) {
            // runs to the end in one call when the slice is null
        }
        return c.clusters();
    }

    /** Works until the slice expires (null: no limit). Returns true when every cell is clustered. */
    public boolean step(Slice slice) {
        if (order == null) {
            order = changes.sorted();
            seen = new boolean[order.size()];
            for (int i = 0; i < order.size(); i++) {
                ChangeSet.Change c = order.get(i);
                indexOf.put(ChangeSet.key(c.x, c.y, c.z), i);
            }
        }
        int work = 0;
        while (next < order.size()) {
            if (seen[next]) {
                next++;
                continue;
            }
            work += grow(next);
            next++;
            if (slice != null && work >= grain) {
                work = 0;
                if (slice.expired()) return next >= order.size();
            }
        }
        return true;
    }

    private int grow(int seed) {
        ChangeSet.Change first = order.get(seed);
        CellKind.Group group = first.kind.group();
        List<ChangeSet.Change> cells = new ArrayList<>();
        List<Integer> queue = new ArrayList<>();
        queue.add(seed);
        seen[seed] = true;
        for (int q = 0; q < queue.size(); q++) {
            ChangeSet.Change c = order.get(queue.get(q));
            cells.add(c);
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        Integer j = indexOf.get(ChangeSet.key(c.x + dx, c.y + dy, c.z + dz));
                        if (j == null || seen[j]) continue;
                        if (order.get(j).kind.group() != group) continue;
                        seen[j] = true;
                        queue.add(j);
                    }
                }
            }
        }
        Collections.sort(cells);
        clusters.add(new Cluster(group, cells, topKeys(group, cells)));
        return cells.size();
    }

    private List<String> topKeys(CellKind.Group group, List<ChangeSet.Change> cells) {
        List<String> out = new ArrayList<>();
        if (group == CellKind.Group.DUG) return out;
        TreeMap<String, Integer> counts = new TreeMap<>();
        for (ChangeSet.Change c : cells) {
            if (c.kind == CellKind.FLUID_REMOVED) continue;
            String key = group == CellKind.Group.FLUID ? fluids.key(c.newId) : blocks.get(c.newId).key;
            counts.merge(key, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        // Most first; ties by key (the TreeMap order, kept by a stable sort).
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        for (int i = 0; i < entries.size() && i < 3; i++) out.add(entries.get(i).getKey());
        return out;
    }

    /** The clusters found so far, in discovery order. */
    public List<Cluster> clusters() {
        return clusters;
    }

    public int done() {
        return next;
    }

    public int total() {
        return order == null ? changes.size() : order.size();
    }
}
