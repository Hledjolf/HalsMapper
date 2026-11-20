package halsmapper.core.network;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Slices;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins survey records into one {@link Network} (V1.1 §2.9.2, as built per HM-009 item 1): the records' exact
 * fields go into one store, the records' shells answer every block the graph's attributes read, and the
 * graph-level rules (merging, growth, classification, thinning, pruning, noise, entrances, ravines) run over the
 * union. The result depends only on the records' contents, never on the order they were made or given in, so the
 * stitched graph is the same whether an area was surveyed in one pass or chunk by chunk (V1.1 §10).
 *
 * <p>Pure: it never touches the game, so a server runs it on a worker thread. As a {@link Stepper} it is the
 * sliced path, one extraction phase per grain.
 */
public final class Stitcher implements Stepper {
    private Extractor ex;
    private WorldView view;
    private Network result;
    private final List<SurveyRecord> sorted;
    private final BlockTable blocks;
    private final NetworkParams p;
    private final String world;
    /** Stored records are packed: each is unpacked into a copy first, a section per grain. */
    private int unpackAt;
    private SurveyCodec.Unpacking unpacking;

    public Stitcher(Collection<SurveyRecord> records, BlockTable blocks, NetworkParams p, String world) {
        List<SurveyRecord> sorted = new ArrayList<>(records);
        Collections.sort(sorted, (a, b) -> a.cz != b.cz ? Integer.compare(a.cz, b.cz) : Integer.compare(a.cx, b.cx));
        this.sorted = sorted;
        this.blocks = blocks;
        this.p = p;
        this.world = world;
    }

    /** One grain of unpacking; true when every record is unpacked. */
    private boolean unpackGrain() {
        while (unpackAt < sorted.size()) {
            SurveyRecord r = sorted.get(unpackAt);
            if (unpacking == null) {
                if (!r.isPacked()) {
                    unpackAt++;
                    continue;
                }
                unpacking = new SurveyCodec.Unpacking(r);
            }
            if (unpacking.step()) {
                sorted.set(unpackAt, unpacking.record());
                unpacking = null;
                unpackAt++;
            }
            return false;
        }
        return true;
    }

    /** The extractor over the unpacked records (as the constructor did before records were packed). */
    private void build() {
        int size = sorted.isEmpty() ? 32 : sorted.get(0).size;
        RecordWorld rw = new RecordWorld(sorted, blocks, size);
        WorldView view = new WorldView(rw);
        // Section buffers shared with the survey's analyses (a 7 x 7-chunk stitch reads hundreds of sections).
        view.usePool(halsmapper.core.world.SectionPool.SHARED);
        this.view = view;
        Grounds grounds = new Grounds(view);
        FieldStore store = new FieldStore(size);
        // Sky sections carry nothing: keep the field up to one section above the highest that holds any analyzed
        // cell (so open space below still sees "above", never the grid's edge). The same bound for every record.
        int top = Integer.MIN_VALUE;
        for (SurveyRecord r : sorted) {
            for (FieldStore.Section s : r.field) {
                if (s != null && s.sy > top && FieldStore.hasVolume(s)) top = s.sy;
            }
        }
        for (SurveyRecord r : sorted) {
            grounds.put(r.heights);
            for (FieldStore.Section s : r.field) {
                if (s != null && s.sy <= top + 1) store.put(s);
            }
        }
        ex = new Extractor(view, grounds, store, p, world);
    }

    /** Stitches at once (on a worker, or in tests). */
    public static Network stitch(Collection<SurveyRecord> records, BlockTable blocks, NetworkParams p, String world) {
        Stitcher s = new Stitcher(records, blocks, p, world);
        Slices.runToEnd(s);
        return s.network();
    }

    /** Where the stitch is, for measuring tests. */
    public String state() {
        return ex == null ? "unpacking " + unpackAt + "/" + sorted.size() : "extractor phase " + ex.phase() + "/" + ex.stage();
    }

    public Network network() {
        return result;
    }

    @Override
    public Status step(Slice slice) {
        if (ex == null) {
            while (!unpackGrain()) {
                if (slice.expired()) return Status.CONTINUE;
            }
            build();
        }
        Status s = ex.step(slice);
        if (s == Status.DONE && result == null) {
            result = ex.network();
            view.giveBack();
        }
        return s;
    }

    /** The records as a world: shells give real blocks, other volume cells a filler solid, the rest air. */
    static final class RecordWorld implements ChunkSource {
        private final Map<Long, SurveyRecord> byChunk = new HashMap<>();
        /** Each record's block keys as this table's ids, made on its first read. */
        private final Map<Long, int[]> idsOf = new HashMap<>();
        private final BlockTable blocks;
        private final NameTable fluids = new NameTable();
        private final NameTable envs = new NameTable();
        private final int size, minS, maxS;
        private final int filler;
        private final int air;

        RecordWorld(List<SurveyRecord> records, BlockTable blocks, int size) {
            this.blocks = blocks;
            this.size = size;
            int lo = 0, hi = -1;
            for (SurveyRecord r : records) {
                byChunk.put(key(r.cx, r.cz), r);
                if (hi < lo) {
                    lo = r.minSection;
                    hi = r.maxSection;
                } else {
                    lo = Math.min(lo, r.minSection);
                    hi = Math.max(hi, r.maxSection);
                }
            }
            this.minS = lo;
            this.maxS = hi;
            int f = -1;
            for (int i = 0; i < blocks.size() && f < 0; i++) {
                BlockInfo b = blocks.get(i);
                if (b.id == i && b.blocksMovement) f = i;
            }
            this.filler = f < 0 ? 0 : f;
            BlockInfo a = blocks.byKey("Empty");
            this.air = a != null ? a.id : 0;
        }

        private static long key(int cx, int cz) {
            return ((long) cx << 32) ^ (cz & 0xffffffffL);
        }

        @Override public int sectionSize() { return size; }
        @Override public int minSection() { return minS; }
        @Override public int maxSection() { return maxS; }

        @Override
        public boolean isLoaded(int cx, int cz) {
            return byChunk.containsKey(key(cx, cz));
        }

        @Override
        public boolean read(int cx, int sy, int cz, SectionData out) {
            SurveyRecord r = byChunk.get(key(cx, cz));
            if (r == null || sy < r.minSection || sy > r.maxSection) return false;
            out.reset(cx, sy, cz);
            FieldStore.Section f = r.section(sy);
            SurveyRecord.Shell sh = r.shell(sy);
            int[] ids = idsOf.get(key(cx, cz));
            if (ids == null) {
                ids = new int[r.blockKeys.size()];
                for (int k = 0; k < ids.length; k++) {
                    BlockInfo b = blocks.byKey(r.blockKeys.get(k));
                    ids[k] = b != null ? b.id : filler;
                }
                idsOf.put(key(cx, cz), ids);
            }
            int n = out.volume();
            for (int i = 0; i < n; i++) {
                if (sh != null && sh.block[i] != 0) {
                    out.blocks[i] = ids[sh.block[i] - 1];
                    if (sh.fluid[i] != 0) {
                        out.fluids[i] = fluids.add(r.fluidKeys.get(sh.fluid[i] - 1));
                        out.fluidLevel[i] = 1;
                    }
                    if (sh.env[i] != 0) out.env[i] = envs.add(r.envKeys.get(sh.env[i] - 1));
                } else if (f != null && (f.flags[i] & FieldStore.OPEN) == 0) {
                    out.blocks[i] = filler;
                } else {
                    out.blocks[i] = air;
                }
            }
            return true;
        }

        @Override public BlockTable blocks() { return blocks; }
        @Override public NameTable fluids() { return fluids; }
        @Override public NameTable environments() { return envs; }
        @Override public String build() { return "survey"; }
    }
}
