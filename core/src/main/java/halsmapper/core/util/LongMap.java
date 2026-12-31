package halsmapper.core.util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A hash map from primitive {@code long} keys to values, with open addressing, so a lookup boxes nothing. The
 * survey looks sections and heightmaps up by packed coordinates millions of times a minute, and a boxed key per
 * lookup was most of its garbage. Not thread-safe; null values aren't stored.
 */
public final class LongMap<V> {
    private long[] keys;
    private Object[] vals;
    private int size;
    private int mask;

    public LongMap() {
        this(16);
    }

    public LongMap(int expected) {
        int cap = Integer.highestOneBit(Math.max(4, expected * 2 - 1)) << 1;
        keys = new long[cap];
        vals = new Object[cap];
        mask = cap - 1;
    }

    private static int mix(long k) {
        long h = k * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32));
    }

    private int slot(long k) {
        int i = mix(k) & mask;
        while (vals[i] != null && keys[i] != k) i = (i + 1) & mask;
        return i;
    }

    @SuppressWarnings("unchecked")
    public V get(long k) {
        return (V) vals[slot(k)];
    }

    public boolean containsKey(long k) {
        return vals[slot(k)] != null;
    }

    /** Stores v under k and returns the earlier value, or null. */
    @SuppressWarnings("unchecked")
    public V put(long k, V v) {
        if (v == null) throw new IllegalArgumentException("null value");
        int i = slot(k);
        V old = (V) vals[i];
        keys[i] = k;
        vals[i] = v;
        if (old == null && ++size * 4 > keys.length * 3) grow();
        return old;
    }

    /** Removes k and returns its value, or null. */
    @SuppressWarnings("unchecked")
    public V remove(long k) {
        int i = slot(k);
        V old = (V) vals[i];
        if (old == null) return null;
        vals[i] = null;
        size--;
        // Shift the entries after it back, so no probe chain is broken by the hole.
        int j = i;
        while (true) {
            j = (j + 1) & mask;
            if (vals[j] == null) break;
            int home = mix(keys[j]) & mask;
            boolean between = i <= j ? (i < home && home <= j) : (i < home || home <= j);
            if (between) continue;
            keys[i] = keys[j];
            vals[i] = vals[j];
            vals[j] = null;
            i = j;
        }
        return old;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public void clear() {
        Arrays.fill(vals, null);
        size = 0;
    }

    /** The values, in no particular order, as a new list. */
    @SuppressWarnings("unchecked")
    public List<V> values() {
        List<V> out = new ArrayList<>(size);
        for (Object v : vals) if (v != null) out.add((V) v);
        return out;
    }

    private void grow() {
        long[] ok = keys;
        Object[] ov = vals;
        keys = new long[ok.length * 2];
        vals = new Object[ok.length * 2];
        mask = keys.length - 1;
        for (int i = 0; i < ok.length; i++) {
            if (ov[i] == null) continue;
            int s = slot(ok[i]);
            keys[s] = ok[i];
            vals[s] = ov[i];
        }
    }
}
