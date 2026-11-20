package halsmapper.core.network;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.work.Pace;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;

/**
 * Computes the distance field for a list of sections into a {@link FieldStore} (V1.1 §2.1). Each section is
 * worked on a box of itself plus the halo: copy the cells into arrays, sweep forward and backward, sweep the
 * distance to unknown cells (for provisional flags), then keep the section's own cells. One grain is one layer
 * of the box, in any of those phases ("copy, then compute": only the copy phase touches the world), or one world
 * read the copy will need (a section, or a heightmap's section), so no grain holds a read and a layer both.
 *
 * <p>Outside the world: below it reads as filled, above it as open. Above a column's analyzed volume
 * (ground + surface band) cells read as "open, at the cap" and are never swept.
 */
public final class FieldJob implements Stepper {
    private static final int COPY = 0, FWD = 1, BWD = 2, PFWD = 3, PBWD = 4, STORE = 5;

    private final WorldView view;
    private final Grounds grounds;
    private final FieldStore store;
    private final NetworkParams p;
    private final List<int[]> todo;
    private final int size, n;
    private final byte[] val, fixed, prov, provFixed, flags;
    private int next;
    private int phase;
    private int layer;
    private int ox, oy, oz;

    FieldJob(WorldView view, Grounds grounds, FieldStore store, NetworkParams p, List<int[]> sections) {
        this.view = view;
        this.grounds = grounds;
        this.store = store;
        this.p = p;
        this.todo = new ArrayList<>(sections);
        this.size = view.sectionSize();
        this.n = size + 2 * p.halo;
        int vol = n * n * n;
        val = new byte[vol];
        fixed = new byte[vol];
        prov = new byte[vol];
        provFixed = new byte[vol];
        flags = new byte[vol];
        startSection();
    }

    public int sectionsDone() {
        return next;
    }

    public int sectionsTotal() {
        return todo.size();
    }

    /** Where the job is, for measuring tests. */
    String state() {
        return next + "/" + todo.size() + " phase " + phase + " layer " + layer;
    }

    private void startSection() {
        phase = COPY;
        layer = 0;
        if (next < todo.size()) {
            int[] s = todo.get(next);
            ox = s[0] * size - p.halo;
            oy = s[1] * size - p.halo;
            oz = s[2] * size - p.halo;
        }
    }

    /**
     * A grain's worst time on a server, less what strict mode allows over: a layer of a 32-block section's box
     * (56 x 56 cells) took up to about 0.3 ms in tests.
     */
    static final long GRAIN_MICROS = 1000;
    private final Pace own = new Pace();

    @Override
    public Status step(Slice slice) {
        return step(slice, own.begin());
    }

    /** A step within a caller's step, sharing its pace. */
    Status step(Slice slice, Pace pace) {
        while (next < todo.size()) {
            if (!pace.room(slice, GRAIN_MICROS)) {
                slice.progress(next, todo.size());
                return Status.CONTINUE;
            }
            grain();
        }
        slice.progress(next, todo.size());
        return Status.DONE;
    }

    private void grain() {
        switch (phase) {
            case COPY:
                // A section read (or a heightmap's) is a grain of its own, before the layer that needs it.
                if (!prefetch(oy + layer)) break;
                copyLayer(layer);
                if (++layer == n) { phase = FWD; layer = n - 1; }
                break;
            case FWD:
                Chamfer.sweepLayer(val, fixed, n, n, n, layer, true, p.cap);
                if (--layer < 0) { phase = BWD; layer = 0; }
                break;
            case BWD:
                Chamfer.sweepLayer(val, fixed, n, n, n, layer, false, p.cap);
                if (++layer == n) { phase = PFWD; layer = n - 1; }
                break;
            case PFWD:
                Chamfer.sweepLayer(prov, provFixed, n, n, n, layer, true, p.cap);
                if (--layer < 0) { phase = PBWD; layer = 0; }
                break;
            case PBWD:
                Chamfer.sweepLayer(prov, provFixed, n, n, n, layer, false, p.cap);
                if (++layer == n) { phase = STORE; layer = 0; }
                break;
            default:
                storeSection();
                next++;
                startSection();
        }
    }

    /**
     * Makes the layer at {@code y} cost no world read: the heightmaps of the chunks it covers, then each section it
     * may read (one whose chunk has analyzed volume this high), at most one read per call. True when nothing was
     * left to read. Only what's read changes, never the values: the copy reads the same cells either way.
     */
    private boolean prefetch(int y) {
        if (y < view.minY() || y > view.maxY()) return true;
        int sy = Math.floorDiv(y, size);
        int cx0 = Math.floorDiv(ox, size), cx1 = Math.floorDiv(ox + n - 1, size);
        int cz0 = Math.floorDiv(oz, size), cz1 = Math.floorDiv(oz + n - 1, size);
        for (int cz = cz0; cz <= cz1; cz++)
            for (int cx = cx0; cx <= cx1; cx++) {
                if (!grounds.prepare(cx, cz)) return false;
                if (view.has(cx, sy, cz) || grounds.maxVolumeTop(cx, cz, p.surfaceBand) < y) continue;
                view.section(cx, sy, cz);
                // A view that never reads (cached only) records a miss instead: nothing to wait for.
                if (view.has(cx, sy, cz)) return false;
            }
        return true;
    }

    /** Per block id: 0 not looked at yet, 1 not a climb, 2 a climb ({@link NetworkParams#isClimbKey}). */
    private byte[] climb = new byte[0];

    private boolean isClimb(BlockInfo b) {
        int id = b.id;
        if (id < 0) return p.isClimbKey(b.key);
        if (id >= climb.length) climb = java.util.Arrays.copyOf(climb, Math.max(id + 1, view.blocks().size()));
        if (climb[id] == 0) climb[id] = (byte) (p.isClimbKey(b.key) ? 2 : 1);
        return climb[id] == 2;
    }

    private void copyLayer(int ly) {
        BlockTable blocks = view.blocks();
        int y = oy + ly;
        int minY = view.minY(), maxY = view.maxY();
        for (int lz = 0; lz < n; lz++) {
            int z = oz + lz;
            for (int lx = 0; lx < n; lx++) {
                int x = ox + lx;
                int i = (ly * n + lz) * n + lx;
                int f = 0;
                int v;
                boolean fix;
                boolean unknown = false;
                if (y < minY) {
                    v = 0;
                    fix = true;
                } else if (y > maxY) {
                    v = p.cap;
                    fix = true;
                    f = FieldStore.OPEN;
                } else {
                    int top = grounds.volumeTop(x, z, p.surfaceBand);
                    if (top == Integer.MIN_VALUE) {
                        unknown = true;
                        v = p.cap;
                        fix = false;
                        f = FieldStore.OPEN | FieldStore.UNKNOWN;
                    } else if (y > top) {
                        v = p.cap;
                        fix = true;
                        f = FieldStore.OPEN;
                    } else {
                        int id = view.block(x, y, z);
                        if (id == WorldView.UNKNOWN) {
                            unknown = true;
                            v = p.cap;
                            fix = false;
                            f = FieldStore.OPEN | FieldStore.UNKNOWN;
                        } else {
                            BlockInfo b = blocks.get(id);
                            f = FieldStore.VOLUME;
                            if (b.blocksMovement || inHitbox(x, y, z)) {
                                v = 0;
                                fix = true;
                            } else {
                                v = p.cap;
                                fix = false;
                                f |= FieldStore.OPEN;
                            }
                            if (isClimb(b)) f |= FieldStore.CLIMB;
                            int fl = view.fluid(x, y, z);
                            if (fl != 0) {
                                f |= FieldStore.WET;
                                if (p.isHazardFluid(view.source().fluids().key(fl))) f |= FieldStore.HAZARD;
                            }
                        }
                    }
                }
                val[i] = (byte) v;
                fixed[i] = (byte) (fix ? 1 : 0);
                prov[i] = (byte) (unknown ? 0 : p.cap);
                provFixed[i] = (byte) (unknown ? 1 : 0);
                flags[i] = (byte) f;
            }
        }
    }

    /**
     * An air cell that a neighbour's tall hitbox fills (playtest 2026-11-16: large stalactites). The data has no
     * rotation, so the neighbour's own neighbours say which way it reaches: one hanging from solid rock above reaches
     * down into this cell; one standing on solid rock below reaches up.
     */
    private boolean inHitbox(int x, int y, int z) {
        BlockInfo above = info(x, y + 1, z);
        if (above != null && above.protrudes && solidAt(x, y + 2, z)) return true;
        BlockInfo below = info(x, y - 1, z);
        return below != null && below.protrudes && solidAt(x, y - 2, z);
    }

    /** A neighbour's block, only if its section is already in the view: the check never reads a section itself. */
    private BlockInfo info(int x, int y, int z) {
        int size = view.source().sectionSize();
        if (!view.has(Math.floorDiv(x, size), Math.floorDiv(y, size), Math.floorDiv(z, size))) return null;
        int id = view.block(x, y, z);
        return id == WorldView.UNKNOWN ? null : view.blocks().get(id);
    }

    private boolean solidAt(int x, int y, int z) {
        BlockInfo b = info(x, y, z);
        return b != null && b.blocksMovement;
    }

    private void storeSection() {
        int[] s = todo.get(next);
        FieldStore.Section out = store.create(s[0], s[1], s[2]);
        int h = p.halo;
        for (int ly = 0; ly < size; ly++) {
            for (int lz = 0; lz < size; lz++) {
                for (int lx = 0; lx < size; lx++) {
                    int i = ((ly + h) * n + (lz + h)) * n + (lx + h);
                    int o = out.index(lx, ly, lz);
                    int f = flags[i];
                    if (prov[i] < p.cap && (f & FieldStore.UNKNOWN) == 0) f |= FieldStore.PROVISIONAL;
                    out.value[o] = val[i];
                    out.flags[o] = (byte) f;
                }
            }
        }
    }
}
