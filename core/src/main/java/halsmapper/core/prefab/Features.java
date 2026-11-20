package halsmapper.core.prefab;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** Merges hits into features (V1.0 §3.6, "Modular features"). */
public final class Features {
    private Features() {}

    /** Bounds within this many blocks join one feature. */
    public static final int GAP = 2;

    /** Groups named hits by family, then joins hits whose bounds are within {@link #GAP}. Nameless hits are left out. */
    public static List<PrefabFeature> merge(List<PrefabHit> hits) {
        TreeMap<String, List<PrefabHit>> byFamily = new TreeMap<>();
        for (PrefabHit h : hits) {
            if (h.prefab == null || h.family == null) continue;
            byFamily.computeIfAbsent(h.family, k -> new ArrayList<>()).add(h);
        }
        List<PrefabFeature> out = new ArrayList<>();
        for (List<PrefabHit> fam : byFamily.values()) {
            fam.sort(Hits.ORDER);
            int n = fam.size();
            int[] parent = new int[n];
            for (int i = 0; i < n; i++) parent[i] = i;
            for (int i = 0; i < n; i++) {
                for (int j = i + 1; j < n; j++) {
                    if (fam.get(i).bounds.near(fam.get(j).bounds, GAP)) union(parent, i, j);
                }
            }
            TreeMap<Integer, List<PrefabHit>> groups = new TreeMap<>();
            for (int i = 0; i < n; i++) groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(fam.get(i));
            for (List<PrefabHit> g : groups.values()) out.add(new PrefabFeature(g.get(0).family, g));
        }
        out.sort((a, b) -> {
            int c = a.bounds.min().compareTo(b.bounds.min());
            return c != 0 ? c : a.family.compareTo(b.family);
        });
        return out;
    }

    private static int find(int[] p, int i) {
        while (p[i] != i) {
            p[i] = p[p[i]];
            i = p[i];
        }
        return i;
    }

    private static void union(int[] p, int a, int b) {
        int ra = find(p, a), rb = find(p, b);
        if (ra == rb) return;
        if (ra < rb) p[rb] = ra;
        else p[ra] = rb;
    }
}
