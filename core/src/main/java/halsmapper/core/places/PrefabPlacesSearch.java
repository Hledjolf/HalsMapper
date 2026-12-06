package halsmapper.core.places;

import halsmapper.core.geom.Pos;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.prefab.Families;
import halsmapper.core.prefab.MatchJob;
import halsmapper.core.prefab.PrefabFinder;
import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.prefab.PrefabQuery;
import halsmapper.core.prefab.SignatureSet;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code findPrefabs} (contract §5) over the prefab finder (V1.0 §3.6). Chunks within the radius are visited
 * nearest first; a chunk whose hits are already in the {@link Index} costs nothing, otherwise its whole column is
 * matched (one section per grain) and the hits are stored. Then {@link PrefabFinder} merges features and picks
 * the nearest.
 */
public final class PrefabPlacesSearch implements Searches.PrefabSearch {
    /** Where signatures, families and cached hits come from. The adapter backs the cache with the inventory. */
    public interface Index {
        /** Null until signature building has finished: the search then answers none for unmatched chunks. */
        SignatureSet signatures();

        Families families();

        /** The chunk's hits, or null when it has never been matched (or was invalidated). */
        List<PrefabHit> hits(String world, int cx, int cz);

        void store(String world, int cx, int cz, List<PrefabHit> hits);
    }

    /** An in-memory index: for tests, and for the adapter before the inventory is wired. */
    public static final class MemoryIndex implements Index {
        private final Map<String, List<PrefabHit>> hits = new HashMap<>();
        public SignatureSet signatures;
        public Families families;

        public MemoryIndex(SignatureSet signatures, Families families) {
            this.signatures = signatures;
            this.families = families;
        }

        private static String key(String world, int cx, int cz) {
            return world + "|" + cx + "|" + cz;
        }

        @Override public SignatureSet signatures() { return signatures; }
        @Override public Families families() { return families; }

        @Override
        public List<PrefabHit> hits(String world, int cx, int cz) {
            return hits.get(key(world, cx, cz));
        }

        @Override
        public void store(String world, int cx, int cz, List<PrefabHit> h) {
            hits.put(key(world, cx, cz), new ArrayList<>(h));
        }

        /** Forget a chunk (after a change). */
        public void invalidate(String world, int cx, int cz) {
            hits.remove(key(world, cx, cz));
        }
    }

    private final Index index;

    /** Finding one feature's floor spot (a few section reads), in microseconds, for the slice check. */
    static final long FLOOR_MICROS = 2000;

    public PrefabPlacesSearch(Index index) {
        this.index = index;
    }

    @Override
    public PlaceJob start(ChunkSource world, WorldPos near, PrefabSpec spec) {
        return new Job(world, near, spec);
    }

    private final class Job implements PlaceJob {
        private final ChunkSource src;
        private final WorldView view;
        private final String world;
        private final PrefabQuery query = new PrefabQuery();
        private final List<int[]> chunks = new ArrayList<>();
        private final List<PrefabHit> found = new ArrayList<>();
        private int next;
        private MatchJob matching;
        private List<Object> result;
        /** A chunk was passed over because the prefabs' signatures are still being built, as they are for a while after start. */
        private boolean tooSoon;
        /** The features found (without their floor spots yet), and each one's floor spot as it's worked out. */
        private List<PrefabFinder.Result> features;
        private List<Pos> floors;

        Job(ChunkSource src, WorldPos near, PrefabSpec spec) {
            this.src = src;
            this.view = new WorldView(src);
            // Cleared after each chunk's matching, which keeps no section past its batch: reuse the buffers.
            this.view.reuseBuffers(true);
            this.world = near.world;
            query.kinds.addAll(spec.kinds);
            query.near = near.pos();
            query.radius = spec.radius;
            query.limit = spec.limit;
            query.minMatch = spec.minMatch;
            int size = src.sectionSize();
            Pos p = near.pos();
            int r = spec.radius;
            int cx0 = Math.floorDiv(p.x - r, size), cx1 = Math.floorDiv(p.x + r, size);
            int cz0 = Math.floorDiv(p.z - r, size), cz1 = Math.floorDiv(p.z + r, size);
            long r2 = (long) r * r;
            List<long[]> order = new ArrayList<>();
            for (int cz = cz0; cz <= cz1; cz++) {
                for (int cx = cx0; cx <= cx1; cx++) {
                    long dx = clampDist(p.x, cx * size, cx * size + size - 1);
                    long dz = clampDist(p.z, cz * size, cz * size + size - 1);
                    long d2 = dx * dx + dz * dz;
                    if (d2 <= r2) order.add(new long[] {d2, cz, cx});
                }
            }
            order.sort((a, b) -> {
                for (int k = 0; k < 3; k++) {
                    if (a[k] != b[k]) return Long.compare(a[k], b[k]);
                }
                return 0;
            });
            for (long[] o : order) chunks.add(new int[] {(int) o[2], (int) o[1]});
        }

        private long clampDist(int v, int lo, int hi) {
            if (v < lo) return lo - v;
            if (v > hi) return v - hi;
            return 0;
        }

        @Override
        public Status step(Slice slice) {
            while (next < chunks.size()) {
                int[] c = chunks.get(next);
                if (matching == null) {
                    if (slice.expired()) break;
                    List<PrefabHit> cached = index.hits(world, c[0], c[1]);
                    if (cached != null) {
                        found.addAll(cached);
                        next++;
                        continue;
                    }
                    SignatureSet sigs = index.signatures();
                    if (sigs == null) tooSoon = true;
                    if (sigs == null || !src.isLoaded(c[0], c[1])) {
                        next++;
                        continue;
                    }
                    matching = new MatchJob(view, sigs, 0, c[0], c[0], src.minSection(), src.maxSection(), c[1], c[1]);
                }
                // The matcher may already hold a finished worker batch: it takes it on this step, expired or not.
                Status st = matching.step(slice);
                if (st == Status.COMPUTE) {
                    slice.progress(next, chunks.size());
                    return Status.COMPUTE;
                }
                if (st != Status.DONE) break;
                List<PrefabHit> hits = matching.result();
                index.store(world, c[0], c[1], hits);
                found.addAll(hits);
                matching = null;
                next++;
                view.clear();
            }
            slice.progress(next, chunks.size());
            if (next < chunks.size()) return Status.CONTINUE;
            // The features without the world (pure), then each one's floor spot, which reads sections: one feature
            // per grain within the slice. The same spots as PrefabFinder.find with the view.
            if (features == null) {
                if (slice.expired()) return Status.CONTINUE;
                features = PrefabFinder.find(found, index.families(), null, query);
                floors = new ArrayList<>();
            }
            boolean didWork = false;
            while (floors.size() < features.size()) {
                if (slice.expired() || (didWork && slice.microsLeft() < FLOOR_MICROS)) return Status.CONTINUE;
                Pos floor = PrefabFinder.floorNear(view, features.get(floors.size()).pos, query.near);
                floors.add(floor);
                didWork = true;
            }
            result = new ArrayList<>();
            for (int k = 0; k < features.size(); k++) {
                PrefabFinder.Result r = features.get(k);
                Pos spot = floors.get(k) == null ? r.pos : floors.get(k);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("family", r.family);
                m.put("prefab", r.prefab);
                m.put("pos", WorldPos.of(world, spot).toJson());
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("min", WorldPos.of(world, r.bounds.min()).toJson());
                b.put("max", WorldPos.of(world, r.bounds.max()).toJson());
                m.put("bounds", b);
                m.put("rotation", (long) r.rotation);
                m.put("match", (long) r.match);
                m.put("pieces", (long) r.pieces);
                result.add(m);
            }
            return Status.DONE;
        }

        /** The matcher's batch on a worker (V1.1 §2.9.3), passed through. */
        @Override
        public java.util.function.Supplier<Object> computation() {
            return matching == null ? null : matching.computation();
        }

        /** With signatures missing the ground wasn't looked at: "not mapped yet", never "nothing matched" (PRO-005). */
        @Override
        public int surveyed() {
            return tooSoon ? 0 : -1;
        }

        @Override
        public Object result() {
            return result;
        }
    }
}
