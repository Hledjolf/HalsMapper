package halsmapper.core.prefab;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/**
 * Every signature built at server start, indexed by the first anchor's block key, plus what was skipped and
 * why (for the Scan tab and the log).
 */
public final class SignatureSet {
    private final List<Signature> all = new ArrayList<>();
    private final TreeMap<String, List<Signature>> byAnchor = new TreeMap<>();
    /** Skip reason to prefab names, in name order. Reasons: small, natural, disabled, empty. */
    private final TreeMap<String, List<String>> skipped = new TreeMap<>();
    private int prefabs;

    void add(Signature s) {
        all.add(s);
        byAnchor.computeIfAbsent(s.anchorKey(), k -> new ArrayList<>()).add(s);
    }

    void skip(String reason, String prefab) {
        skipped.computeIfAbsent(reason, k -> new ArrayList<>()).add(prefab);
    }

    void countPrefab() {
        prefabs++;
    }

    /** Signatures whose first anchor is this block key, in build order. */
    public List<Signature> withAnchor(String key) {
        List<Signature> l = byAnchor.get(key);
        return l == null ? Collections.<Signature>emptyList() : Collections.unmodifiableList(l);
    }

    /** First-anchor keys, sorted. */
    public List<String> anchorKeys() {
        return new ArrayList<>(byAnchor.keySet());
    }

    public List<Signature> all() {
        return Collections.unmodifiableList(all);
    }

    /** Prefab names skipped for a reason (small, natural, disabled, empty). */
    public List<String> skipped(String reason) {
        List<String> l = skipped.get(reason);
        return l == null ? Collections.<String>emptyList() : Collections.unmodifiableList(l);
    }

    /** Prefabs that got at least one signature. */
    public int prefabCount() {
        return prefabs;
    }

    public int size() {
        return all.size();
    }
}
