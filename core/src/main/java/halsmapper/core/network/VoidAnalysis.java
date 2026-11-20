package halsmapper.core.network;

import halsmapper.core.work.Slice;
import halsmapper.core.work.Slices;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * The void analyzer for one world (V1.1 §2): add areas (chunk ranges and section bands) in any order, report
 * changed cells, and ask for the network over everything added. Distance fields are kept per section and are
 * exact (halo), so the network comes out the same whether the area was added whole, by region or chunk by
 * chunk (§2.5). A change recomputes only the sections within the cap of it, then the network.
 *
 * <p>Two ways to run: {@link #job()} returns a {@link Stepper} (one layer or one phase per grain) for the work
 * slicer; {@link #network()} runs whatever is pending to the end, for tests and small areas.
 */
public final class VoidAnalysis {
    private final WorldView view;
    private final NetworkParams params;
    private final String world;
    private final Grounds grounds;
    private final FieldStore store;
    private final TreeSet<Long> pending = new TreeSet<>();
    private Network network;

    public VoidAnalysis(WorldView view, String world, NetworkParams params) {
        this.view = view;
        this.world = world;
        this.params = params;
        this.grounds = new Grounds(view);
        this.store = new FieldStore(view.sectionSize());
    }

    public FieldStore field() {
        return store;
    }

    public NetworkParams params() {
        return params;
    }

    private static long key(int cx, int sy, int cz) {
        return FieldStore.key(cx, sy, cz);
    }

    /** Adds the chunks cx0..cx1, cz0..cz1 (inclusive), sections sy0..sy1, to the analyzed area. */
    public void add(int cx0, int cz0, int cx1, int cz1, int sy0, int sy1) {
        int lo = Math.max(sy0, view.source().minSection()), hi = Math.min(sy1, view.source().maxSection());
        for (int sy = lo; sy <= hi; sy++)
            for (int cz = Math.min(cz0, cz1); cz <= Math.max(cz0, cz1); cz++)
                for (int cx = Math.min(cx0, cx1); cx <= Math.max(cx0, cx1); cx++) {
                    if (!store.has(cx, sy, cz)) pending.add(key(cx, sy, cz));
                }
        network = null;
    }

    /** Adds one chunk, all of its sections. */
    public void addChunk(int cx, int cz) {
        add(cx, cz, cx, cz, view.source().minSection(), view.source().maxSection());
    }

    /**
     * A cell changed (placed, broken, or a neighbour chunk loaded). Re-reads its section and recomputes every
     * analyzed section within the cap's reach (V1.1 §2.5).
     */
    public void changed(int x, int y, int z) {
        int s = view.sectionSize();
        int cx = Math.floorDiv(x, s), sy = Math.floorDiv(y, s), cz = Math.floorDiv(z, s);
        view.forget(cx, sy, cz);
        grounds.forget(cx, cz);
        int reach = params.halo + 1;
        int cx0 = Math.floorDiv(x - reach, s), cx1 = Math.floorDiv(x + reach, s);
        int cz0 = Math.floorDiv(z - reach, s), cz1 = Math.floorDiv(z + reach, s);
        // A column's ground can move the analyzed volume by the band, so the reach on y is the whole column.
        for (int scx = cx0; scx <= cx1; scx++)
            for (int scz = cz0; scz <= cz1; scz++)
                for (int ssy = view.source().minSection(); ssy <= view.source().maxSection(); ssy++) {
                    if (store.has(scx, ssy, scz)) {
                        store.remove(scx, ssy, scz);
                        pending.add(key(scx, ssy, scz));
                    }
                }
        network = null;
    }

    /** A chunk loaded or unloaded: forget what was read of it and recompute everything within reach. */
    public void chunkChanged(int cx, int cz) {
        int s = view.sectionSize();
        for (int sy = view.source().minSection(); sy <= view.source().maxSection(); sy++) view.forget(cx, sy, cz);
        grounds.forget(cx, cz);
        int r = (params.halo + params.ravineWidth + s - 1) / s;
        for (int scz = cz - r; scz <= cz + r; scz++)
            for (int scx = cx - r; scx <= cx + r; scx++)
                for (int sy = view.source().minSection(); sy <= view.source().maxSection(); sy++) {
                    if (store.has(scx, sy, scz)) {
                        store.remove(scx, sy, scz);
                        pending.add(key(scx, sy, scz));
                    }
                }
        network = null;
    }

    private List<int[]> takePending() {
        List<int[]> out = new ArrayList<>();
        for (long k : pending) {
            int cx = (int) (k >> 42);
            int sy = (int) ((k >> 21) & 0x1fffff);
            int cz = (int) (k & 0x1fffff);
            out.add(new int[] {signed21(cx & 0x1fffff), signed21(sy), signed21(cz)});
        }
        pending.clear();
        return out;
    }

    private static int signed21(int v) {
        return (v & 0x100000) != 0 ? v | ~0x1fffff : v;
    }

    /** The extractor of the last {@link #job()}, for measuring tests in this package. */
    Extractor lastExtractor;

    /** The work still to do, as one job: pending sections' fields, then the network. */
    public Stepper job() {
        final FieldJob fields = new FieldJob(view, grounds, store, params, takePending());
        final Extractor ex = new Extractor(view, grounds, store, params, world);
        lastExtractor = ex;
        return new Stepper() {
            private boolean fieldsDone;

            @Override
            public Status step(Slice slice) {
                if (!fieldsDone) {
                    if (fields.step(slice) != Status.DONE) return Status.CONTINUE;
                    fieldsDone = true;
                }
                Status s = ex.step(slice);
                if (s == Status.DONE) network = ex.network();
                return s;
            }
        };
    }

    /** The network over everything added, computing what's pending first. */
    public Network network() {
        if (network == null || !pending.isEmpty()) Slices.runToEnd(job());
        return network;
    }
}
