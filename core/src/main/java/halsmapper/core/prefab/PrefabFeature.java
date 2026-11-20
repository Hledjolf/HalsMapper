package halsmapper.core.prefab;

import halsmapper.core.geom.Box;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A modular feature: the hits of one family whose bounds touch or lie within 2 blocks of each other (a
 * mineshaft, a dungeon, a settlement), or a single hit on its own (V1.0 §3.6). Finder rows and
 * {@code findPrefabs} results are features, not pieces.
 */
public final class PrefabFeature {
    public final String family;
    /** The pieces, in {@link Hits#ORDER}. */
    public final List<PrefabHit> pieces;
    /** The bounds of the whole group. */
    public final Box bounds = new Box();
    /** The largest piece (by bounds volume; ties by name, then position). */
    public final PrefabHit largest;
    /**
     * The pieces' mean match weighted by each piece's counted blocks (V1.0 §3.6), rounded down. A piece whose block
     * count is unknown (tiers 1 and 2) weighs 1.
     */
    public final int match;

    PrefabFeature(String family, List<PrefabHit> pieces) {
        this.family = family;
        List<PrefabHit> sorted = new ArrayList<>(pieces);
        sorted.sort(Hits.ORDER);
        this.pieces = Collections.unmodifiableList(sorted);
        PrefabHit big = null;
        long sum = 0, weight = 0;
        for (PrefabHit h : sorted) {
            bounds.add(h.bounds);
            int w = Math.max(1, h.blocks);
            sum += (long) h.match * w;
            weight += w;
            if (big == null || h.bounds.volume() > big.bounds.volume()
                || (h.bounds.volume() == big.bounds.volume() && h.prefab.compareTo(big.prefab) < 0)) {
                big = h;
            }
        }
        this.largest = big;
        this.match = weight == 0 ? 0 : (int) (sum / weight);
    }

    public int pieceCount() {
        return pieces.size();
    }

    @Override
    public String toString() {
        return family + " x" + pieces.size() + " " + bounds;
    }
}
