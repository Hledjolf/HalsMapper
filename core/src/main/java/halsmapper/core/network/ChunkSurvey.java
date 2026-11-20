package halsmapper.core.network;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.util.Hash64;
import halsmapper.core.work.Pace;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Slices;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.Heightmap;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Analyzes one chunk column into a {@link SurveyRecord} (V1.1 §2.9.1), from a source holding the chunk and its
 * halo (the eight neighbours' columns). Pure: it reads only the source it's given, so on a server the source is a
 * copy and this runs on a worker thread (V1.1 §2.9.3, "copy, then compute").
 *
 * <p>Sections whose halo box lies wholly above the analyzed volume (ground + the surface band) of every column
 * it covers, with no unknown column, are open at the cap by definition and are filled in without sweeping: most of
 * a world's height is sky.
 *
 * <p>Also a {@link Stepper} (the sliced path, for servers without worker threads), in short grains: the
 * heightmaps a section read at a time, the sky test a section at a time, the field one layer at a time (each
 * section it reads is a grain of its own first), then the shell and hashes one layer at a time (likewise), then
 * the Surface part (each section it still needs a grain of its own first).
 */
public final class ChunkSurvey implements Stepper {
    private static final int HEIGHTS = 0, SKY = 1, FIELD = 2, SHELL = 3, KEEP = 4, TOPS = 5, SURFACE = 6, DONE = 7;
    private static final int[][] AROUND = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};

    private final ChunkSource src;
    private final WorldView view;
    private final Grounds grounds;
    private final NetworkParams p;
    private final int cx, cz, size, minS, maxS;
    private final SurveyRecord rec;
    private final FieldStore store;
    private FieldJob fields;
    private final List<Integer> synth = new ArrayList<>();
    private final List<int[]> sweep = new ArrayList<>();
    private final Map<String, Integer> blockIdx = new HashMap<>();
    private final Map<String, Integer> fluidIdx = new HashMap<>();
    private final Map<String, Integer> envIdx = new HashMap<>();
    /** The chunks the halo covers. */
    private final int ccx0, ccx1, ccz0, ccz1;
    private int[] keyHash;
    private int phase;
    private int sy;
    private int hcol;
    private int ly;
    private Hash64 hash;
    private SurveyRecord.Shell shell;
    private SectionData sec;
    private boolean anyVolume;

    public ChunkSurvey(ChunkSource src, int cx, int cz, NetworkParams p, SurveyRecord.Source source) {
        this.src = src;
        this.view = new WorldView(src);
        view.usePool(halsmapper.core.world.SectionPool.SHARED);
        this.grounds = new Grounds(view);
        this.p = p;
        this.cx = cx;
        this.cz = cz;
        this.size = src.sectionSize();
        this.minS = src.minSection();
        this.maxS = src.maxSection();
        this.rec = new SurveyRecord(cx, cz, size, minS, maxS, source);
        this.store = new FieldStore(size);
        this.ccx0 = Math.floorDiv(cx * size - p.halo, size);
        this.ccx1 = Math.floorDiv(cx * size + size - 1 + p.halo, size);
        this.ccz0 = Math.floorDiv(cz * size - p.halo, size);
        this.ccz1 = Math.floorDiv(cz * size + size - 1 + p.halo, size);
        for (int k = 0; k < SurveyRecord.NEIGHBOURS.length; k++) {
            int[] d = SurveyRecord.NEIGHBOURS[k];
            if (!src.isLoaded(cx + d[0], cz + d[1])) rec.unknownNeighbours |= 1 << k;
        }
    }

    /** Runs the whole analysis at once (on a worker, or in tests). */
    public static SurveyRecord analyse(ChunkSource src, int cx, int cz, NetworkParams p, SurveyRecord.Source source) {
        ChunkSurvey s = new ChunkSurvey(src, cx, cz, p, source);
        Slices.runToEnd(s);
        return s.record();
    }

    /** The record, once {@link #step} has answered DONE. */
    public SurveyRecord record() {
        return phase == DONE ? rec : null;
    }

    /** Where the analysis is, for measuring tests: phase, section, layer (and the field job's). */
    public String state() {
        return "phase " + phase + " s" + sy + " l" + ly + (phase == FIELD ? " field " + fields.state() : "");
    }

    /** True when the section's halo box is all above the analyzed volume of every column it covers. */
    private boolean skyOnly(int s) {
        int h = p.halo;
        int boxBottom = s * size - h;
        int x0 = cx * size - h, x1 = cx * size + size - 1 + h;
        int z0 = cz * size - h, z1 = cz * size + size - 1 + h;
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                int top = grounds.volumeTop(x, z, p.surfaceBand);
                if (top == Integer.MIN_VALUE) return false;
                if (top >= boxBottom) return false;
            }
        }
        return true;
    }

    /** A grain's worst time on a server, less what strict mode allows over (a shell layer: about 0.3 ms in tests). */
    static final long GRAIN_MICROS = 1000;
    private final Pace own = new Pace();

    @Override
    public Status step(Slice slice) {
        return step(slice, own.begin());
    }

    /** A step within a caller's step (the survey job's), sharing its pace. */
    public Status step(Slice slice, Pace pace) {
        while (phase < DONE) {
            if (phase == FIELD) {
                // The field job checks the slice itself, grain by grain.
                if (fields.step(slice, pace) != Status.DONE) return Status.CONTINUE;
                for (int s : synth) synthesize(s);
                phase = SHELL;
                sy = minS;
                ly = 0;
                keyHash = src.blocks().keyHashes();
                continue;
            }
            if (!pace.room(slice, GRAIN_MICROS)) {
                slice.progress(phase, DONE);
                return Status.CONTINUE;
            }
            grain();
        }
        slice.progress(DONE, DONE);
        return Status.DONE;
    }

    /** One grain: at most one section read, one section's sky test, or one layer of the shell. */
    private void grain() {
        switch (phase) {
            case HEIGHTS: {
                // The heightmaps of the chunk and the chunks its halo covers, a section read per grain.
                int w = ccx1 - ccx0 + 1, n = w * (ccz1 - ccz0 + 1);
                while (hcol < n) {
                    if (!grounds.prepare(ccx0 + hcol % w, ccz0 + hcol / w)) return;
                    hcol++;
                }
                phase = SKY;
                sy = minS;
                return;
            }
            case SKY:
                if (skyOnly(sy)) synth.add(sy);
                else sweep.add(new int[] {cx, sy, cz});
                if (++sy > maxS) {
                    fields = new FieldJob(view, grounds, store, p, sweep);
                    phase = FIELD;
                }
                return;
            case SHELL:
                if (shellGrain() && ++sy > maxS) phase = KEEP;
                return;
            case KEEP:
                for (int s = minS; s <= maxS; s++) rec.field.add(store.get(cx, s, cz));
                phase = TOPS;
                return;
            case TOPS: {
                Heightmap h = grounds.chunk(cx, cz);
                for (int lz = 0; lz < size; lz++)
                    for (int lx = 0; lx < size; lx++) {
                        rec.heights.setTop(lx, lz, h.top(lx, lz));
                        rec.heights.setGround(lx, lz, h.ground(lx, lz));
                    }
                phase = SURFACE;
                return;
            }
            default:
                if (!surfaceGrain()) return;
                phase = DONE;
                // The record holds its own copies; the section buffers go to the next chunk's analysis.
                sec = null;
                view.giveBack();
        }
    }

    /**
     * The Surface part (V1.1 §2.9.1, V1.2 §1.7): per column the fluid just above the ground, per 8 x 8 cell the
     * environment at its centre's ground (the zone until the generator gives one), as a {@link
     * halsmapper.core.directions.WorldSurface} reads them. A section not yet in the view is read and ends the grain
     * (the heightmaps already read the sections from the top down to the ground, so that's rare). True when done.
     */
    private boolean surfaceGrain() {
        int ox = cx * size, oz = cz * size;
        for (int lz = 0; lz < size; lz++)
            for (int lx = 0; lx < size; lx++) {
                int g = rec.heights.ground(lx, lz);
                if (g == Heightmap.NONE || g == Heightmap.UNKNOWN) continue;
                if (!view.prefetch(ox + lx, g, oz + lz, ox + lx, g + 1, oz + lz)) return false;
            }
        SurveyRecord.Surface sf = new SurveyRecord.Surface(size);
        for (int lz = 0; lz < size; lz++)
            for (int lx = 0; lx < size; lx++) {
                int g = rec.heights.ground(lx, lz);
                if (g == Heightmap.NONE || g == Heightmap.UNKNOWN) continue;
                int f = view.fluid(ox + lx, g + 1, oz + lz);
                if (f != 0) sf.fluid[lz * size + lx] = (short) sf.index(src.fluids().key(f));
            }
        for (int c = 0; c < sf.cells * sf.cells; c++) {
            int lx = sf.centre(c % sf.cells), lz = sf.centre(c / sf.cells);
            int g = rec.heights.ground(lx, lz);
            if (g == Heightmap.NONE || g == Heightmap.UNKNOWN) continue;
            SectionData s = view.sectionAt(ox + lx, g, oz + lz);
            if (s == null) continue;
            int e = s.env[s.index(lx, Math.floorMod(g, size), lz)];
            if (e != 0) sf.zone[c] = sf.index(src.environments().key(e));
        }
        rec.surface = sf;
        return true;
    }

    /** A sky-only section: open at the cap, outside the analyzed volume, nothing provisional. */
    private void synthesize(int s) {
        FieldStore.Section out = store.create(cx, s, cz);
        java.util.Arrays.fill(out.value, (byte) p.cap);
        java.util.Arrays.fill(out.flags, (byte) FieldStore.OPEN);
    }

    /** Is (x, y, z) an open cell inside the analyzed volume? Unknown cells aren't; cells above it are never read. */
    private boolean openInVolume(int x, int y, int z) {
        int top = grounds.volumeTop(x, z, p.surfaceBand);
        if (top == Integer.MIN_VALUE || y > top) return false;
        int id = view.block(x, y, z);
        if (id == WorldView.UNKNOWN) return false;
        return !view.blocks().get(id).blocksMovement;
    }

    /** True when some column of the chunk is unknown or has analyzed volume reaching the section's floor less one. */
    private boolean anyVolumeIn(int s) {
        int ox = cx * size, oy = s * size, oz = cz * size;
        for (int lz = 0; lz < size; lz++)
            for (int lx = 0; lx < size; lx++) {
                int top = grounds.volumeTop(ox + lx, oz + lz, p.surfaceBand);
                if (top == Integer.MIN_VALUE || top >= oy - 1) return true;
            }
        return false;
    }

    /**
     * Reads one section the shell of section {@code s} may need, if one is still unread: the section itself, then
     * those beside, above and below it whose chunk's analyzed volume reaches them. True when none was left.
     */
    private boolean prefetchShell(int s) {
        if (!view.has(cx, s, cz)) {
            view.section(cx, s, cz);
            if (view.has(cx, s, cz)) return false;
        }
        if (!anyVolumeIn(s)) return true;
        for (int[] d : AROUND) {
            int ncx = cx + d[0], nsy = s + d[1], ncz = cz + d[2];
            if (nsy < minS || nsy > maxS || view.has(ncx, nsy, ncz)) continue;
            if (grounds.maxVolumeTop(ncx, ncz, p.surfaceBand) < nsy * size) continue;
            view.section(ncx, nsy, ncz);
            if (view.has(ncx, nsy, ncz)) return false;
        }
        return true;
    }

    /**
     * One grain of section {@link #sy}'s shell and hash: first the reads it needs, a section per grain, then one
     * layer of cells per grain (the same cells in the same order as a whole section at once). True when finished.
     */
    private boolean shellGrain() {
        int s = sy;
        if (ly == 0) {
            if (!prefetchShell(s)) return false;
            sec = view.section(cx, s, cz);
            if (sec == null) return true;
            hash = new Hash64();
            shell = null;
            anyVolume = anyVolumeIn(s);
        }
        shellLayer(s, ly);
        if (++ly < size) return false;
        int hi = 2 * (s - minS);
        rec.hashes[hi] = hash.hi();
        rec.hashes[hi + 1] = hash.lo();
        sec = null;
        hash = null;
        shell = null;
        ly = 0;
        return true;
    }

    private void shellLayer(int s, int ly) {
        BlockTable blocks = view.blocks();
        int ox = cx * size, oy = s * size, oz = cz * size;
        for (int lz = 0; lz < size; lz++) {
            for (int lx = 0; lx < size; lx++) {
                int i = sec.index(lx, ly, lz);
                int id = sec.blocks[i];
                hash.add(id >= 0 && id < keyHash.length ? keyHash[id] : 0);
                if (!anyVolume) continue;
                int x = ox + lx, y = oy + ly, z = oz + lz;
                BlockInfo b = blocks.get(id);
                boolean shellCell;
                if (!b.blocksMovement) {
                    int top = grounds.volumeTop(x, z, p.surfaceBand);
                    shellCell = top == Integer.MIN_VALUE || y <= top;
                } else {
                    shellCell = openInVolume(x + 1, y, z) || openInVolume(x - 1, y, z) || openInVolume(x, y + 1, z)
                        || openInVolume(x, y - 1, z) || openInVolume(x, y, z + 1) || openInVolume(x, y, z - 1);
                }
                if (!shellCell) continue;
                if (shell == null) {
                    shell = new SurveyRecord.Shell(s, sec.volume());
                    rec.shells.add(shell);
                }
                shell.block[i] = (short) (1 + index(blockIdx, rec.blockKeys, b.key));
                int fl = sec.fluids[i];
                if (fl != 0) shell.fluid[i] = (short) (1 + index(fluidIdx, rec.fluidKeys, src.fluids().key(fl)));
                int e = sec.env[i];
                if (e != 0) shell.env[i] = (short) (1 + index(envIdx, rec.envKeys, src.environments().key(e)));
            }
        }
    }

    private static int index(Map<String, Integer> idx, List<String> keys, String key) {
        Integer i = idx.get(key);
        if (i == null) {
            i = keys.size();
            keys.add(key);
            idx.put(key, i);
        }
        return i;
    }

    /** A section's content hash, as stored in records, over block keys: equal for equal content across builds. */
    public static int[] sectionHash(SectionData sec, BlockTable blocks) {
        Hash64 hash = new Hash64();
        int[] kh = blocks.keyHashes();
        for (int i = 0; i < sec.blocks.length; i++) {
            int id = sec.blocks[i];
            hash.add(id >= 0 && id < kh.length ? kh[id] : 0);
        }
        return new int[] {hash.hi(), hash.lo()};
    }
}
