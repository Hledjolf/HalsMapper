package halsmapper.core.prefab;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tier 3 detection over an area (V1.0 §3.6): one section per grain. In each section, every cell holding some
 * signature's first-anchor block is tried for those signatures. Runs only when a PrefabFinder query or
 * {@code wants: prefabs} asks.
 *
 * <p>When it's done, overlapping hits of one family are thinned to the best (a symmetric prefab matches in
 * several orientations; near-identical variants match the same spot): of two hits whose bounds overlap by at
 * least half the smaller box, the one with the higher match wins, then more counted blocks, then the name, the
 * position and the rotation. Hits of different families may overlap (a dungeon inside a cave node).
 */
public final class MatchJob implements Stepper {
    private final WorldView view;
    private final BlockTable blocks;
    private final int minMatch;
    private final Map<Integer, List<Signature>> byAnchorId = new HashMap<>();
    private final int cx0, cx1, sy0, sy1, cz0, cz1;
    private final long total;
    private long done;
    private final List<Cand> cands = new ArrayList<>();
    private List<PrefabHit> result;
    /** Sections [batchFrom, batchTo) out on a worker, with each one's candidates and whether it saw a miss. */
    private boolean computing;
    private long batchFrom;
    private long batchTo;
    private final List<List<Cand>> batchCands = new ArrayList<>();
    private final List<Boolean> batchOk = new ArrayList<>();
    /** Sections the last attempt wanted and didn't have: read here, on the world thread, one per grain. */
    private final List<int[]> toRead = new ArrayList<>();
    /** Running estimate of one inline section's matching, in microseconds. */
    private long grainMicros = 3000;

    /** Most sections matched in one computation on a worker. */
    static final int MAX_BATCH = 8;
    /** One section read, in microseconds. */
    static final long READ_MICROS = 600;
    /** A section read, measured. */
    private final halsmapper.core.work.Cost readCost = new halsmapper.core.work.Cost(READ_MICROS);

    private static final class Cand {
        final Signature sig;
        final Pos anchor;
        final int match;
        final Box bounds;

        Cand(Signature sig, Pos anchor, int match) {
            this.sig = sig;
            this.anchor = anchor;
            this.match = match;
            this.bounds = sig.boundsAt(anchor.x, anchor.y, anchor.z);
        }
    }

    /**
     * Sections cx0..cx1, sy0..sy1, cz0..cz1 inclusive (section coordinates), clamped to the world's sections.
     */
    public MatchJob(WorldView view, SignatureSet signatures, int minMatch, int cx0, int cx1, int sy0, int sy1, int cz0, int cz1) {
        this.view = view;
        this.blocks = view.blocks();
        this.minMatch = minMatch;
        this.cx0 = Math.min(cx0, cx1);
        this.cx1 = Math.max(cx0, cx1);
        this.sy0 = Math.max(Math.min(sy0, sy1), view.source().minSection());
        this.sy1 = Math.min(Math.max(sy0, sy1), view.source().maxSection());
        this.cz0 = Math.min(cz0, cz1);
        this.cz1 = Math.max(cz0, cz1);
        this.total = this.sy1 < this.sy0 ? 0
            : (long) (this.cx1 - this.cx0 + 1) * (this.sy1 - this.sy0 + 1) * (this.cz1 - this.cz0 + 1);
        for (String k : signatures.anchorKeys()) {
            if (blocks.byKey(k) == null) continue;
            byAnchorId.put(blocks.byKey(k).id, signatures.withAnchor(k));
        }
    }

    /** The hits, in anchor-position then name order; null until DONE. */
    public List<PrefabHit> result() {
        return result;
    }

    /**
     * Matching is pure arithmetic over copied sections, so it runs off the world thread (V1.1 §2.9.3): a batch of
     * sections is matched on a worker (or inline, one at a time, when there are no workers) against the view in
     * cache-only mode. A section whose matching wanted a section not yet read is redone after this thread reads what
     * was missing; only complete sections' candidates are kept, so the hits are the same as reading on demand.
     */
    @Override
    public Status step(Slice slice) {
        if (computing) {
            slice.result(); // rethrows what the computation threw
            computing = false;
            applyBatch();
        }
        boolean workers = slice.workersAvailable();
        boolean didWork = false;
        while (done < total) {
            if (!toRead.isEmpty()) {
                if (slice.expired() || (didWork && (slice.microsLeft() < READ_MICROS || !readCost.fits(slice)))) break;
                int[] c = toRead.remove(0);
                long t = halsmapper.core.work.Cost.mark(slice);
                view.section(c[0], c[1], c[2]);
                readCost.measure(t, slice);
                didWork = true;
                continue;
            }
            if (workers) {
                // The place on a worker is reserved in the step that hands the work over (CD-105).
                if (!slice.workerRoom()) break;
                batchFrom = done;
                batchTo = Math.min(total, done + MAX_BATCH);
                computing = true;
                slice.progress(done, total);
                return Status.COMPUTE;
            }
            if (slice.expired() || (didWork && slice.microsLeft() < grainMicros)) break;
            long before = slice.microsLeft();
            batchFrom = done;
            batchTo = done + 1;
            attemptBatch();
            applyBatch();
            measure(before, slice.microsLeft());
            didWork = true;
        }
        slice.progress(done, total);
        if (done < total) return Status.CONTINUE;
        if (result == null) result = thin();
        return Status.DONE;
    }

    @Override
    public java.util.function.Supplier<Object> computation() {
        if (!computing) return null;
        return () -> {
            attemptBatch();
            return Boolean.TRUE;
        };
    }

    /** Matches sections [batchFrom, batchTo) on cache hits only, noting per section whether it saw a miss. */
    private void attemptBatch() {
        batchCands.clear();
        batchOk.clear();
        int nx = cx1 - cx0 + 1, nz = cz1 - cz0 + 1;
        view.cachedOnly(true);
        try {
            for (long i = batchFrom; i < batchTo; i++) {
                int cx = cx0 + (int) (i % nx);
                int cz = cz0 + (int) ((i / nx) % nz);
                int sy = sy0 + (int) (i / ((long) nx * nz));
                List<Cand> found = new ArrayList<>();
                boolean before = view.hasMisses();
                scan(cx, sy, cz, found);
                batchCands.add(found);
                batchOk.add(before == view.hasMisses() && !before);
            }
        } finally {
            view.cachedOnly(false);
        }
    }

    /** Keeps the complete sections in order up to the first that saw a miss; queues the misses to read. */
    private void applyBatch() {
        for (int k = 0; k < batchOk.size(); k++) {
            if (!batchOk.get(k)) break;
            cands.addAll(batchCands.get(k));
            done++;
        }
        toRead.addAll(view.takeMisses());
        batchCands.clear();
        batchOk.clear();
    }

    /** Folds one inline grain's measured time into the estimate. */
    private void measure(long before, long after) {
        if (before == Long.MAX_VALUE || after == Long.MAX_VALUE) return;
        long used = before - after;
        // A slow grain counts at once (an overrun is a dear way to learn); faster ones average in.
        if (used > grainMicros) grainMicros = Math.max(grainMicros, Math.min(halsmapper.core.work.Cost.CAP, used));
        else if (used > 0) grainMicros = (grainMicros * 3 + used) / 4;
    }

    private void scan(int cx, int sy, int cz, List<Cand> out) {
        SectionData s = view.section(cx, sy, cz);
        if (s == null || byAnchorId.isEmpty()) return;
        int size = s.size;
        for (int ly = 0; ly < size; ly++) {
            for (int lz = 0; lz < size; lz++) {
                for (int lx = 0; lx < size; lx++) {
                    List<Signature> sigs = byAnchorId.get(s.blocks[s.index(lx, ly, lz)]);
                    if (sigs == null) continue;
                    int x = s.originX() + lx, y = s.originY() + ly, z = s.originZ() + lz;
                    for (Signature sig : sigs) {
                        int m = Matcher.match(view, blocks, sig, x, y, z, minMatch);
                        if (m >= minMatch) out.add(new Cand(sig, new Pos(x, y, z), m));
                    }
                }
            }
        }
    }

    private List<PrefabHit> thin() {
        List<Cand> order = new ArrayList<>(cands);
        order.sort((a, b) -> {
            if (a.match != b.match) return Integer.compare(b.match, a.match);
            if (a.sig.counted != b.sig.counted) return Integer.compare(b.sig.counted, a.sig.counted);
            int c = a.sig.prefab.compareTo(b.sig.prefab);
            if (c != 0) return c;
            c = a.anchor.compareTo(b.anchor);
            if (c != 0) return c;
            c = Integer.compare(a.sig.rotation, b.sig.rotation);
            if (c != 0) return c;
            c = Boolean.compare(a.sig.mirrored, b.sig.mirrored);
            return c != 0 ? c : Integer.compare(a.sig.palette, b.sig.palette);
        });
        List<Cand> kept = new ArrayList<>();
        for (Cand c : order) {
            boolean clash = false;
            for (Cand k : kept) {
                if (k.sig.family.equals(c.sig.family) && overlapsHalf(k.bounds, c.bounds)) {
                    clash = true;
                    break;
                }
            }
            if (!clash) kept.add(c);
        }
        List<PrefabHit> out = new ArrayList<>();
        for (Cand c : kept) {
            out.add(new PrefabHit(c.sig.prefab, c.sig.family, c.anchor, c.sig.rotation, c.sig.mirrored, c.match, c.bounds, 3, c.sig.counted));
        }
        out.sort(Hits.ORDER);
        return out;
    }

    /** Overlap volume at least half the smaller box's volume. */
    static boolean overlapsHalf(Box a, Box b) {
        long ox = Math.min(a.maxX, b.maxX) - Math.max(a.minX, b.minX) + 1;
        long oy = Math.min(a.maxY, b.maxY) - Math.max(a.minY, b.minY) + 1;
        long oz = Math.min(a.maxZ, b.maxZ) - Math.max(a.minZ, b.minZ) + 1;
        if (ox <= 0 || oy <= 0 || oz <= 0) return false;
        long overlap = ox * oy * oz;
        long smaller = Math.min(a.volume(), b.volume());
        return overlap * 2 >= smaller;
    }
}
