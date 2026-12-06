package halsmapper.core.places;

import halsmapper.core.geom.Pos;
import halsmapper.core.prefab.MatchJob;
import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.prefab.SignatureSet;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The prefabs a viewer may be in or near (V1.1 §4.3.5): the chunks within {@link #NEAR} blocks, matched now if they never
 * were, and what's already known of the ones around them (a prefab is kept with the chunk its first anchor is in). Nothing
 * while the signatures are still being built, or with no index.
 */
final class PrefabsNear implements Stepper {
    static final int NEAR = 16;

    private final ChunkSource src;
    private final PrefabPlacesSearch.Index index;
    private final String world;
    private final List<int[]> chunks = new ArrayList<>();
    private final List<PrefabHit> hits = new ArrayList<>();
    private WorldView view;
    private MatchJob matching;
    private int next;

    /** {@code index} may be null. */
    PrefabsNear(ChunkSource src, PrefabPlacesSearch.Index index, String world, Pos at) {
        this.src = src;
        this.index = index;
        this.world = world;
        if (index == null) return;
        int size = src.sectionSize();
        int cx0 = Math.floorDiv(at.x - NEAR, size), cx1 = Math.floorDiv(at.x + NEAR, size);
        int cz0 = Math.floorDiv(at.z - NEAR, size), cz1 = Math.floorDiv(at.z + NEAR, size);
        for (int cz = cz0 - 1; cz <= cz1 + 1; cz++) {
            for (int cx = cx0 - 1; cx <= cx1 + 1; cx++) {
                chunks.add(new int[] {cx, cz, cx >= cx0 && cx <= cx1 && cz >= cz0 && cz <= cz1 ? 1 : 0});
            }
        }
    }

    List<PrefabHit> hits() {
        return hits;
    }

    @Override
    public Supplier<Object> computation() {
        return matching == null ? null : matching.computation();
    }

    @Override
    public Status step(Slice slice) {
        while (next < chunks.size()) {
            int[] c = chunks.get(next);
            if (matching == null) {
                List<PrefabHit> known = index.hits(world, c[0], c[1]);
                SignatureSet sigs = known != null || c[2] == 0 ? null : index.signatures();
                if (sigs == null || !src.isLoaded(c[0], c[1])) {
                    if (known != null) hits.addAll(known);
                    next++;
                    continue;
                }
                if (slice.expired()) return Status.CONTINUE;
                if (view == null) {
                    view = new WorldView(src);
                    view.reuseBuffers(true);
                }
                matching = new MatchJob(view, sigs, 0, c[0], c[0], src.minSection(), src.maxSection(), c[1], c[1]);
            }
            Status s = matching.step(slice);
            if (s != Status.DONE) return s;
            index.store(world, c[0], c[1], matching.result());
            hits.addAll(matching.result());
            matching = null;
            view.clear();
            next++;
        }
        // Families the operator has turned off are never named.
        if (index != null && index.families() != null) hits.removeIf(h -> !index.families().enabled(h.prefab));
        return Status.DONE;
    }
}
