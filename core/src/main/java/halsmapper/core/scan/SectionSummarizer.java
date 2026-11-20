package halsmapper.core.scan;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.geom.Pos;
import halsmapper.core.inventory.PendingCells;
import halsmapper.core.inventory.SectionSummary;
import halsmapper.core.util.Hash64;
import halsmapper.core.world.Heightmap;
import halsmapper.core.world.SectionData;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Turns one copied section into a {@link SectionSummary} (design V1.0 §2.1): pure computation on arrays.
 *
 * <p>Exposure needs the six neighbours' touching layers. A neighbour that isn't available yet leaves the
 * cells along that face "pending": they aren't counted as exposed until {@link #finishFace} gets the
 * neighbour's layer. An all-open, fluid-free section takes a fast path (V1.0 §1.3a).
 */
public final class SectionSummarizer {
    private SectionSummarizer() {}

    /** The touching layer of the neighbour across one face of a section, or null when unknown. */
    public interface Neighbours {
        FaceMask face(int cx, int sy, int cz, int face);
    }

    public static final class Output {
        public final SectionSummary summary;
        /** This section's own six boundary layers, indexed by face. */
        public final FaceMask[] faces;
        /** Null when exposure is complete (also kept on the summary, {@link SectionSummary#pending}). */
        public final PendingCells pending;

        Output(SectionSummary summary, FaceMask[] faces, PendingCells pending) {
            this.summary = summary;
            this.faces = faces;
            this.pending = pending;
        }
    }

    public static int opposite(int face) {
        return face ^ 1;
    }

    /** Neighbour section coordinates across a face: {cx, sy, cz}. */
    public static int[] across(int cx, int sy, int cz, int face) {
        switch (face) {
            case SectionSummary.WEST: return new int[] {cx - 1, sy, cz};
            case SectionSummary.EAST: return new int[] {cx + 1, sy, cz};
            case SectionSummary.DOWN: return new int[] {cx, sy - 1, cz};
            case SectionSummary.UP: return new int[] {cx, sy + 1, cz};
            case SectionSummary.NORTH: return new int[] {cx, sy, cz - 1};
            default: return new int[] {cx, sy, cz + 1};
        }
    }

    private static int axis(int face) {
        return face / 2;
    }

    /** One block id and no fluid throughout, with the block open: the fast-path case. */
    public static boolean isUniformOpen(SectionData s, BlockTable bt) {
        int id = s.blocks[0];
        if (!bt.get(id).isOpen()) return false;
        for (int i = 0; i < s.blocks.length; i++) {
            if (s.blocks[i] != id || s.fluids[i] != 0) return false;
        }
        return true;
    }

    /**
     * The content hash a summary carries and revalidation recomputes: per cell, the hash of the block's key and the
     * fluid's id, never the runtime block id, which changes between server boots (probe P13, HM-010). A uniform
     * open section hashes as (key, volume) without the loop, the same way every time.
     */
    public static int[] contentHash(SectionData s, BlockTable bt) {
        return contentHash(s, bt, null);
    }

    /** As {@link #contentHash(SectionData, BlockTable)}, hashing fluids by key when the fluid table is given. */
    public static int[] contentHash(SectionData s, BlockTable bt, NameTable fluids) {
        Hash64 h = new Hash64();
        int[] kh = bt.keyHashes();
        if (isUniformOpen(s, bt)) {
            h.add(-1).add(bt.keyHash(s.blocks[0])).add(s.volume());
        } else {
            for (int i = 0; i < s.blocks.length; i++) {
                int id = s.blocks[i];
                h.add(id >= 0 && id < kh.length ? kh[id] : bt.keyHash(id));
                int f = s.fluids[i];
                h.add(f == 0 ? 0 : fluids == null ? f : fluids.keyHash(f));
            }
        }
        return new int[] {h.hi(), h.lo()};
    }

    /** This section's six boundary layers (what its neighbours need). */
    public static FaceMask[] faces(SectionData s, BlockTable bt) {
        int n = s.size;
        FaceMask[] f = new FaceMask[6];
        for (int k = 0; k < 6; k++) f[k] = new FaceMask(n);
        for (int a = 0; a < n; a++) {
            for (int b = 0; b < n; b++) {
                layer(s, bt, f[SectionSummary.WEST], 0, 0, a, b);
                layer(s, bt, f[SectionSummary.EAST], 0, n - 1, a, b);
                layer(s, bt, f[SectionSummary.DOWN], 1, 0, a, b);
                layer(s, bt, f[SectionSummary.UP], 1, n - 1, a, b);
                layer(s, bt, f[SectionSummary.NORTH], 2, 0, a, b);
                layer(s, bt, f[SectionSummary.SOUTH], 2, n - 1, a, b);
            }
        }
        return f;
    }

    private static void layer(SectionData s, BlockTable bt, FaceMask m, int axis, int fixed, int a, int b) {
        int n = s.size;
        int lx, ly, lz;
        if (axis == 0) {
            lx = fixed; ly = a; lz = b;
        } else if (axis == 1) {
            ly = fixed; lz = a; lx = b;
        } else {
            lz = fixed; ly = a; lx = b;
        }
        int i = s.index(lx, ly, lz);
        int fi = FaceMask.index(axis, lx, ly, lz, n);
        if (bt.get(s.blocks[i]).isOpen()) m.setOpen(fi);
        if (s.fluids[i] != 0) m.setFluid(fi);
    }

    public static Output summarize(SectionData s, BlockTable bt, NameTable fluids, NameTable envs,
                                   Neighbours nb, long tick, String build) {
        int n = s.size;
        SectionSummary sum = new SectionSummary(s.cx, s.sy, s.cz, n);
        sum.tick = tick;
        sum.build = build;
        int[] h = contentHash(s, bt, fluids);
        sum.hashHi = h[0];
        sum.hashLo = h[1];
        sum.columnTop = new short[n * n];
        sum.columnGround = new short[n * n];
        Arrays.fill(sum.columnTop, (short) -1);
        Arrays.fill(sum.columnGround, (short) -1);

        if (isUniformOpen(s, bt)) {
            BlockInfo b = bt.get(s.blocks[0]);
            sum.blocks.put(b.key, s.volume());
            sum.air = s.volume();
            if (b.cls == BlockClass.BUILT) sum.built = s.volume();
            bumpEnv(sum, s, envs);
            FaceMask[] f = new FaceMask[6];
            for (int k = 0; k < 6; k++) f[k] = FaceMask.allOpen(n);
            return new Output(sum, f, null);
        }

        FaceMask[] nbr = new FaceMask[6];
        for (int k = 0; k < 6; k++) nbr[k] = nb == null ? null : nb.face(s.cx, s.sy, s.cz, k);

        int ox = s.originX(), oy = s.originY(), oz = s.originZ();
        PendingCells pending = new PendingCells();
        int pendingFaces = 0;
        // Histograms are counted per runtime id first and turned into keys once at the end: a string-keyed map
        // update for each of 32,768 cells made a summary take about 13 ms (self-test, 2026-11-10). Same counts.
        int nIds = bt.size();
        int[] blockCount = new int[nIds];
        int[] exposedCount = new int[nIds];
        int[] fluidCount = new int[fluids.size()];
        int[] envCount = new int[envs.size()];
        boolean[] open = new boolean[s.volume()];
        BlockInfo[] info = new BlockInfo[s.volume()];
        for (int i = 0; i < s.volume(); i++) {
            info[i] = bt.get(s.blocks[i]);
            open[i] = info[i].isOpen();
        }
        for (int ly = 0; ly < n; ly++) {
            for (int lz = 0; lz < n; lz++) {
                for (int lx = 0; lx < n; lx++) {
                    int i = s.index(lx, ly, lz);
                    BlockInfo b = info[i];
                    int id = s.blocks[i];
                    if (id >= 0 && id < nIds) blockCount[id]++; else SectionSummary.bump(sum.blocks, b.key);
                    if (open[i]) sum.air++;
                    if (b.cls == BlockClass.BUILT) sum.built++;
                    int fl = s.fluids[i];
                    if (fl != 0) {
                        if (fl > 0 && fl < fluidCount.length) fluidCount[fl]++; else SectionSummary.bump(sum.fluids, fluids.key(fl));
                    }
                    int en = s.env[i];
                    if (en != 0) {
                        if (en > 0 && en < envCount.length) envCount[en]++; else SectionSummary.bump(sum.env, envs.key(en));
                    }
                    int col = lz * n + lx;
                    if (b.blocksMovement) sum.columnTop[col] = (short) ly;
                    if (Heightmap.isTerrain(b)) sum.columnGround[col] = (short) ly;

                    // Fluid surface: fluid with an open, fluid-free cell above.
                    if (s.fluids[i] != 0) {
                        boolean airAbove;
                        if (ly + 1 < n) {
                            int up = s.index(lx, ly + 1, lz);
                            airAbove = open[up] && s.fluids[up] == 0;
                        } else {
                            FaceMask m = nbr[SectionSummary.UP];
                            int fi = FaceMask.index(1, lx, ly, lz, n);
                            airAbove = m != null && m.open(fi) && !m.fluid(fi);
                            if (m == null) {
                                // The section above isn't known yet: decide when it is (finishFace). Playtest
                                // 2026-11-12: a lake whose surface was a section's top layer was never found.
                                pending.cells.add(new int[] {i, 1 << SectionSummary.UP, -1, PENDING_FLUID_SURFACE});
                                pending.keys.add(fluids.key(s.fluids[i]));
                                pendingFaces |= 1 << SectionSummary.UP;
                            }
                        }
                        if (airAbove) {
                            if (sum.fluidSurface.size() < SectionSummary.MAX_FLUID_SURFACE) {
                                sum.fluidSurface.add(new SectionSummary.FluidSpot(new Pos(ox + lx, oy + ly, oz + lz), fluids.key(s.fluids[i])));
                            } else {
                                sum.fluidSurfaceOverflow++;
                            }
                        }
                    }

                    if (b.isAir()) continue;
                    boolean exposed = false;
                    int unknown = 0;
                    for (int f = 0; f < 6 && !exposed; f++) {
                        int nx = lx, ny = ly, nz = lz;
                        switch (f) {
                            case SectionSummary.WEST: nx--; break;
                            case SectionSummary.EAST: nx++; break;
                            case SectionSummary.DOWN: ny--; break;
                            case SectionSummary.UP: ny++; break;
                            case SectionSummary.NORTH: nz--; break;
                            default: nz++; break;
                        }
                        if (nx >= 0 && nx < n && ny >= 0 && ny < n && nz >= 0 && nz < n) {
                            int j = s.index(nx, ny, nz);
                            if (open[j] || s.fluids[j] != 0) exposed = true;
                        } else {
                            FaceMask m = nbr[f];
                            if (m == null) {
                                unknown |= 1 << f;
                            } else if (m.exposes(FaceMask.index(axis(f), lx, ly, lz, n))) {
                                exposed = true;
                            }
                        }
                    }
                    if (exposed) {
                        if (id >= 0 && id < nIds) exposedCount[id]++; else SectionSummary.bump(sum.exposed, b.key);
                    }
                    int slot = -1;
                    if (b.cls == BlockClass.ORE) {
                        if (sum.ores.size() < SectionSummary.MAX_ORES) {
                            slot = sum.ores.size();
                            sum.ores.add(new SectionSummary.OreSpot(new Pos(ox + lx, oy + ly, oz + lz), b.key, exposed));
                        } else {
                            sum.oreOverflow++;
                        }
                    }
                    if (!exposed && unknown != 0) {
                        pending.cells.add(new int[] {i, unknown, slot});
                        pending.keys.add(b.key);
                        pendingFaces |= unknown;
                    }
                }
            }
        }
        for (int id = 0; id < nIds; id++) {
            if (blockCount[id] != 0) SectionSummary.bump(sum.blocks, bt.get(id).key, blockCount[id]);
            if (exposedCount[id] != 0) SectionSummary.bump(sum.exposed, bt.get(id).key, exposedCount[id]);
        }
        for (int f = 1; f < fluidCount.length; f++) {
            if (fluidCount[f] != 0) SectionSummary.bump(sum.fluids, fluids.key(f), fluidCount[f]);
        }
        for (int e = 1; e < envCount.length; e++) {
            if (envCount[e] != 0) SectionSummary.bump(sum.env, envs.key(e), envCount[e]);
        }
        sum.pendingFaces = pendingFaces;
        sum.pending = pendingFaces == 0 ? null : pending;
        return new Output(sum, faces(s, bt), sum.pending);
    }

    private static void bumpEnv(SectionSummary sum, SectionData s, NameTable envs) {
        for (int i = 0; i < s.env.length; i++) {
            if (s.env[i] != 0) SectionSummary.bump(sum.env, envs.key(s.env[i]));
        }
    }

    /**
     * Finishes exposure along one face with the neighbour's touching layer. Returns true when the summary
     * changed (new exposed cells). Clears the face from {@code pendingFaces}.
     */
    /** A pending cell's fourth entry: a fluid cell on the top layer whose surface waits for the section above. */
    static final int PENDING_FLUID_SURFACE = 1;

    public static boolean finishFace(SectionSummary sum, int face, FaceMask neighbour) {
        PendingCells pending = sum.pending;
        if ((sum.pendingFaces & (1 << face)) == 0 || pending == null) return false;
        int n = sum.size;
        boolean changed = false;
        for (int k = 0; k < pending.cells.size(); k++) {
            int[] c = pending.cells.get(k);
            if (c[1] == 0 || (c[1] & (1 << face)) == 0) continue;
            int i = c[0];
            int lx = i % n, lz = (i / n) % n, ly = i / (n * n);
            if (c.length > 3 && c[3] == PENDING_FLUID_SURFACE) {
                int fi = FaceMask.index(axis(face), lx, ly, lz, n);
                if (neighbour.open(fi) && !neighbour.fluid(fi)) {
                    Pos at = new Pos(sum.cx * n + lx, sum.sy * n + ly, sum.cz * n + lz);
                    if (sum.fluidSurface.size() < SectionSummary.MAX_FLUID_SURFACE) {
                        sum.fluidSurface.add(new SectionSummary.FluidSpot(at, pending.keys.get(k)));
                    } else {
                        sum.fluidSurfaceOverflow++;
                    }
                    changed = true;
                }
                c[1] = 0;
                continue;
            }
            if (neighbour.exposes(FaceMask.index(axis(face), lx, ly, lz, n))) {
                SectionSummary.bump(sum.exposed, pending.keys.get(k));
                if (c[2] >= 0) sum.ores.get(c[2]).exposed = true;
                c[1] = 0;
                changed = true;
            } else {
                c[1] &= ~(1 << face);
            }
        }
        sum.pendingFaces &= ~(1 << face);
        if (sum.pendingFaces == 0) sum.pending = null;
        return changed;
    }
}
