package halsmapper.core.network;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.geom.Compass;
import halsmapper.core.geom.Pos;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.Heightmap;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Turns a {@link FieldStore} into a {@link Network} (V1.1 §2.2-§2.4, §2.7): chamber candidates, the merge
 * tree of maxima, watershed growth, elongation classes, distance-ordered thinning to a skeleton, the skeleton
 * graph, noise clean-up, then attributes.
 *
 * <p>It works on the union of the store's sections as one grid, in index order throughout, so the result
 * depends only on the field, never on the order sections were analyzed in (V1.1 §2.5). Each phase is one
 * grain; thinning is one grain per distance level.
 */
final class Extractor implements Stepper {
    // Cell kinds in the grid.
    static final byte OUT = 0, FILLED = 1, SPACE = 2, SKY = 3, UNK = 4, ABOVE = 5;

    private final WorldView view;
    private final Grounds grounds;
    private final FieldStore store;
    private final NetworkParams p;
    private final String world;
    private final int size;

    // Grid
    private int gx0, gy0, gz0, nx, ny, nz, cells;
    private byte[] v, kind, flags;
    private boolean[] ravine, wide, obj;
    private int[] label;

    // Chamber candidates
    private final List<Cand> cands = new ArrayList<>();
    private int[] candOf;
    private int[] groupUf;
    private final List<Group> groups = new ArrayList<>();
    private int[] mergeUf;

    // Skeleton graph
    private final List<PNode> pnodes = new ArrayList<>();
    private final List<PEdge> pedges = new ArrayList<>();
    private int[] nodeOf;

    private Network result;
    private int phase;
    private int level;

    private static final int[][] OFF26 = new int[26][];
    private static final int[][] OFF6 = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    static {
        int k = 0;
        for (int dy = -1; dy <= 1; dy++)
            for (int dz = -1; dz <= 1; dz++)
                for (int dx = -1; dx <= 1; dx++)
                    if (dx != 0 || dy != 0 || dz != 0) OFF26[k++] = new int[] {dx, dy, dz};
    }

    static final class Cand {
        final int id;
        final int value;
        final List<Integer> cells = new ArrayList<>();
        int rep;

        Cand(int id, int value) {
            this.id = id;
            this.value = value;
        }
    }

    static final class Group {
        final List<Cand> members = new ArrayList<>();
        int peakValue;
        Cand peak;
        boolean hall;
        boolean noSplit;
        final List<Integer> cells = new ArrayList<>();
    }

    static final class PNode {
        NodeType type;
        int cell;
        Group group;
        boolean border;
        int skyCell = -1;
        boolean removed;
        final List<PEdge> edges = new ArrayList<>();
    }

    static final class PEdge {
        PNode a, b;
        List<Integer> path = new ArrayList<>();
        boolean removed;
    }

    Extractor(WorldView view, Grounds grounds, FieldStore store, NetworkParams p, String world) {
        this.view = view;
        this.grounds = grounds;
        this.store = store;
        this.p = p;
        this.world = world;
        this.size = view.sectionSize();
    }

    Network network() {
        return result;
    }

    /**
     * The slice of the step running now, for phases to pause in; null when run at once (on a worker, in tests). A
     * phase that pauses keeps its place in fields and continues on the next grain, so the result is the same however
     * the work was cut (the goldens and the chunk-order tests run both ways).
     */
    private Slice sl;
    private int workDone;
    private boolean paused;
    /** Work units (cells, roughly) between looks at the clock. */
    static final int CHECK_EVERY = 1024;
    /** A phase stops when less than this is left of the slice, in microseconds. */
    static final long MARGIN_MICROS = 500;

    /** Counts work; every {@link #CHECK_EVERY} units, true when the slice is (nearly) used up: return and resume. */
    private boolean pause(int units) {
        workDone += units;
        if (workDone < CHECK_EVERY) return false;
        workDone = 0;
        if (sl == null || !(sl.expired() || sl.microsLeft() < MARGIN_MICROS)) return false;
        paused = true;
        return true;
    }

    private int fillAt = -1;

    /**
     * Fills a grid-sized array a piece per check of the slice (a whole one takes milliseconds); true when done,
     * false when paused part way (call again with the same array).
     */
    private boolean fillPaced(int[] a, int value) {
        if (fillAt < 0) fillAt = 0;
        while (fillAt < a.length) {
            int end = Math.min(a.length, fillAt + 32768);
            java.util.Arrays.fill(a, fillAt, end, value);
            fillAt = end;
            if (fillAt < a.length && pause(CHECK_EVERY)) return false;
        }
        fillAt = -1;
        return true;
    }

    @Override
    public Status step(Slice slice) {
        sl = slice;
        try {
            boolean first = true;
            while (result == null) {
                if (slice.expired() || paused || (!first && slice.microsLeft() < MARGIN_MICROS)) {
                    paused = false;
                    return Status.CONTINUE;
                }
                first = false;
                grain();
            }
            return Status.DONE;
        } finally {
            sl = null;
        }
    }

    /** The phase now, for measuring tests (0 grid ... 11 finish). */
    int phase() {
        return phase;
    }

    /** The phase's own stage, where it has stages (for measuring tests). */
    int stage() {
        switch (phase) {
            case 5: return cgStage;
            case 9: return skStage;
            case 10: return clLoop;
            case 11: return fnStage;
            default: return -1;
        }
    }

    private void grain() {
        switch (phase) {
            case 0: if (buildGrid()) phase++; break;
            case 1: if (dropSmallSpaces()) phase++; break;
            case 2: if (findCandidates()) phase++; break;
            case 3: if (buildBuckets()) phase++; break;
            case 4: if (mergeTree()) phase++; break;
            case 5: if (classifyGroups()) { level = 1; phase++; } break;
            case 6: if (buildLevels()) phase++; break;
            case 7:
                if (thinLevel(level) && ++level > p.cap) phase++;
                break;
            case 8: if (thinFinalGrain()) phase++; break;
            case 9: if (buildSkeletonGraph()) phase++; break;
            case 10: if (cleanup()) phase++; break;
            default: if (finish()) phase = 12; break;
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Grid
    // ---------------------------------------------------------------------------------------------------

    private int idx(int x, int y, int z) {
        return (y * nz + z) * nx + x;
    }

    private int cx(int i) { return i % nx; }
    private int cz(int i) { return (i / nx) % nz; }
    private int cy(int i) { return i / (nx * nz); }

    private Pos pos(int i) {
        return new Pos(gx0 + cx(i), gy0 + cy(i), gz0 + cz(i));
    }

    /** Neighbour index, or -1 outside the grid. */
    private int nb(int i, int dx, int dy, int dz) {
        int x = cx(i) + dx, y = cy(i) + dy, z = cz(i) + dz;
        if (x < 0 || y < 0 || z < 0 || x >= nx || y >= ny || z >= nz) return -1;
        return idx(x, y, z);
    }

    private List<FieldStore.Section> gridSecs;
    private int[] gridRavine;
    private int gridRow;
    private int gridSec;
    private int gridAlloc;

    /** Builds the grid: sizes and arrays, then the ravine limits row by row, then the sections one at a time. */
    private boolean buildGrid() {
        if (gridSecs == null) {
            List<FieldStore.Section> secs = store.sorted();
            int minCx = Integer.MAX_VALUE, minSy = Integer.MAX_VALUE, minCz = Integer.MAX_VALUE;
            int maxCx = Integer.MIN_VALUE, maxSy = Integer.MIN_VALUE, maxCz = Integer.MIN_VALUE;
            for (FieldStore.Section s : secs) {
                minCx = Math.min(minCx, s.cx); maxCx = Math.max(maxCx, s.cx);
                minSy = Math.min(minSy, s.sy); maxSy = Math.max(maxSy, s.sy);
                minCz = Math.min(minCz, s.cz); maxCz = Math.max(maxCz, s.cz);
            }
            if (secs.isEmpty()) {
                nx = ny = nz = 0;
                cells = 0;
            } else {
                gx0 = minCx * size; gy0 = minSy * size; gz0 = minCz * size;
                nx = (maxCx - minCx + 1) * size; ny = (maxSy - minSy + 1) * size; nz = (maxCz - minCz + 1) * size;
                cells = nx * ny * nz;
            }
            gridSecs = secs;
            gridRow = 0;
            gridSec = 0;
            gridAlloc = 0;
        }
        // Grid-sized arrays take milliseconds each to zero: one per check of the slice.
        while (gridAlloc < 8) {
            switch (gridAlloc++) {
                case 0: v = new byte[cells]; break;
                case 1: kind = new byte[cells]; break;
                case 2: flags = new byte[cells]; break;
                case 3: ravine = new boolean[cells]; break;
                case 4: wide = new boolean[cells]; break;
                case 5: label = new int[cells]; break;
                case 6:
                    if (!fillPaced(label, -1)) {
                        gridAlloc--;
                        return false;
                    }
                    break;
                default: gridRavine = new int[nx * nz]; break;
            }
            if (pause(CHECK_EVERY)) return false;
        }
        int[] ravineLimit = gridRavine;
        while (gridRow < nz) {
            int z = gridRow++;
            for (int x = 0; x < nx; x++) ravineLimit[z * nx + x] = ravineLimit(gx0 + x, gz0 + z);
            if (pause(nx * p.ravineWidth * 4)) return false;
        }
        while (gridSec < gridSecs.size()) {
            FieldStore.Section s = gridSecs.get(gridSec++);
            int bx = s.cx * size - gx0, by = s.sy * size - gy0, bz = s.cz * size - gz0;
            for (int ly = 0; ly < size; ly++)
                for (int lz = 0; lz < size; lz++)
                    for (int lx = 0; lx < size; lx++) {
                        int o = s.index(lx, ly, lz);
                        int i = idx(bx + lx, by + ly, bz + lz);
                        int f = s.flags[o];
                        v[i] = s.value[o];
                        flags[i] = (byte) f;
                        int wx = gx0 + bx + lx, wy = gy0 + by + ly, wz = gz0 + bz + lz;
                        if ((f & FieldStore.UNKNOWN) != 0) {
                            kind[i] = UNK;
                        } else if ((f & FieldStore.OPEN) == 0) {
                            kind[i] = FILLED;
                        } else if ((f & FieldStore.VOLUME) == 0) {
                            kind[i] = ABOVE;
                        } else {
                            int g = grounds.ground(wx, wz);
                            if (g == Heightmap.NONE || g == Heightmap.UNKNOWN || wy > g) {
                                int rl = ravineLimit[(bz + lz) * nx + (bx + lx)];
                                if (rl != Integer.MIN_VALUE && rl - wy > p.ravineDepth) {
                                    kind[i] = SPACE;
                                    ravine[i] = true;
                                } else {
                                    kind[i] = SKY;
                                }
                            } else {
                                kind[i] = SPACE;
                            }
                        }
                    }
            if (pause(size * size * size)) return false;
        }
        gridSecs = null;
        gridRavine = null;
        return true;
    }

    /**
     * The surrounding ground height a column sits in a cut of: along x and along z, the lower of the highest
     * ground within the ravine width on each side; the higher of the two axes. MIN_VALUE when neither side rises.
     */
    private int ravineLimit(int x, int z) {
        int best = Integer.MIN_VALUE;
        for (int axis = 0; axis < 2; axis++) {
            int lo = Integer.MIN_VALUE, hi = Integer.MIN_VALUE;
            for (int d = 1; d <= p.ravineWidth; d++) {
                int a = axis == 0 ? grounds.ground(x - d, z) : grounds.ground(x, z - d);
                int b = axis == 0 ? grounds.ground(x + d, z) : grounds.ground(x, z + d);
                if (a > lo && a != Heightmap.UNKNOWN) lo = a;
                if (b > hi && b != Heightmap.UNKNOWN) hi = b;
            }
            int side = Math.min(lo, hi);
            if (side > best) best = side;
        }
        return best <= Heightmap.UNKNOWN ? Integer.MIN_VALUE : best;
    }

    private boolean[] dsSeen;
    private int[] dsQueue;
    private int dsS;
    private boolean dsInFlood;
    private int dsHead;
    private int dsTail;

    /** Open spaces smaller than the minimum become "above" (not analyzed): a flood from each, resumable. */
    private boolean dropSmallSpaces() {
        if (dsSeen == null) {
            dsSeen = new boolean[cells];
            dsS = 0;
            dsInFlood = false;
            if (pause(CHECK_EVERY)) return false;
        }
        if (dsQueue == null) {
            dsQueue = new int[Math.max(1, cells)];
            if (pause(CHECK_EVERY)) return false;
        }
        boolean[] seen = dsSeen;
        int[] queue = dsQueue;
        while (true) {
            if (dsInFlood) {
                while (dsHead < dsTail) {
                    int c = queue[dsHead++];
                    for (int[] d : OFF6) {
                        int n = nb(c, d[0], d[1], d[2]);
                        if (n >= 0 && kind[n] == SPACE && !seen[n]) {
                            seen[n] = true;
                            queue[dsTail++] = n;
                        }
                    }
                    if (pause(6)) return false;
                }
                if (dsTail < p.minSpaceCells) {
                    for (int k = 0; k < dsTail; k++) kind[queue[k]] = ABOVE;
                }
                dsInFlood = false;
                dsS++;
                continue;
            }
            if (dsS >= cells) break;
            int s = dsS;
            if (kind[s] != SPACE || seen[s]) {
                dsS++;
                if (pause(1)) return false;
                continue;
            }
            dsHead = 0;
            dsTail = 0;
            queue[dsTail++] = s;
            seen[s] = true;
            dsInFlood = true;
        }
        dsSeen = null;
        dsQueue = null;
        return true;
    }

    // ---------------------------------------------------------------------------------------------------
    // Chambers (V1.1 §2.2)
    // ---------------------------------------------------------------------------------------------------

    private boolean[] fcSeen;
    private int fcS;

    /** Maxima of the field at or above the chamber minimum, plateaus collapsed: one cell at a time, resumable. */
    private boolean findCandidates() {
        if (candOf == null) {
            candOf = new int[cells];
            if (pause(CHECK_EVERY)) return false;
        }
        if (fcSeen == null) {
            if (!fillPaced(candOf, -1)) return false;
            fcSeen = new boolean[cells];
            fcS = 0;
            if (pause(CHECK_EVERY)) return false;
        }
        boolean[] seen = fcSeen;
        List<Integer> plateau = new ArrayList<>();
        while (fcS < cells) {
            int s = fcS++;
            if (kind[s] != SPACE || seen[s] || v[s] < p.chamberMin) {
                if (pause(1)) return false;
                continue;
            }
            int val = v[s];
            plateau.clear();
            plateau.add(s);
            seen[s] = true;
            boolean isMax = true;
            for (int k = 0; k < plateau.size(); k++) {
                int c = plateau.get(k);
                for (int[] d : OFF26) {
                    int n = nb(c, d[0], d[1], d[2]);
                    if (n < 0 || kind[n] != SPACE) continue;
                    if (v[n] > val) isMax = false;
                    if (v[n] == val && !seen[n]) {
                        seen[n] = true;
                        plateau.add(n);
                    }
                }
            }
            if (isMax) {
                Cand c = new Cand(cands.size(), val);
                long sx = 0, sy = 0, sz = 0;
                for (int cell : plateau) {
                    c.cells.add(cell);
                    candOf[cell] = c.id;
                    sx += cx(cell);
                    sy += cy(cell);
                    sz += cz(cell);
                }
                int n = plateau.size();
                long best = Long.MAX_VALUE;
                for (int cell : plateau) {
                    long dx = (long) cx(cell) * n - sx, dy = (long) cy(cell) * n - sy, dz = (long) cz(cell) * n - sz;
                    long d2 = dx * dx + dy * dy + dz * dz;
                    if (d2 < best) {
                        best = d2;
                        c.rep = cell;
                    }
                }
                cands.add(c);
            }
            if (pause(plateau.size() * 27)) return false;
        }
        fcSeen = null;
        groupUf = new int[cands.size()];
        for (int k = 0; k < groupUf.length; k++) groupUf[k] = k;
        return true;
    }

    private static int find(int[] uf, int a) {
        while (uf[a] != a) {
            uf[a] = uf[uf[a]];
            a = uf[a];
        }
        return a;
    }

    /** Union keeping the smaller index as root, so roots are deterministic. */
    private static void union(int[] uf, int a, int b) {
        int ra = find(uf, a), rb = find(uf, b);
        if (ra == rb) return;
        if (ra < rb) uf[rb] = ra;
        else uf[ra] = rb;
    }

    /**
     * Space cells by field value (index ascending within a value), built once: the merge tree and every growth pass
     * walk them. The cell kinds don't change after the small spaces are dropped, so one build serves all.
     */
    private List<int[]> bk;
    private int[] bkCount;
    private int[] bkFill;
    private int bkStage;
    private int bkI;

    private boolean buildBuckets() {
        if (bkStage == 0) {
            bkCount = new int[p.cap + 2];
            bkI = 0;
            bkStage = 1;
        }
        if (bkStage == 1) {
            while (bkI < cells) {
                int i = bkI++;
                if (kind[i] == SPACE) bkCount[Math.min(v[i], p.cap + 1)]++;
                if (pause(1)) return false;
            }
            bk = new ArrayList<>();
            for (int val = 0; val <= p.cap + 1; val++) bk.add(new int[bkCount[val]]);
            bkFill = new int[p.cap + 2];
            bkI = 0;
            bkStage = 2;
        }
        if (bkStage == 2) {
            while (bkI < cells) {
                int i = bkI++;
                if (kind[i] == SPACE) {
                    int b = Math.min(v[i], p.cap + 1);
                    bk.get(b)[bkFill[b]++] = i;
                }
                if (pause(1)) return false;
            }
            bkCount = null;
            bkFill = null;
            bkStage = 3;
        }
        return true;
    }

    private int[] mtPeakV;
    private int[] mtPeakCand;
    private boolean[] mtDone;
    private int mtVal = -2;
    private int mtJ;
    private int mtI;

    /** The merge tree over values, highest first, a cell at a time; then the overlap rule, a candidate at a time. */
    private boolean mergeTree() {
        while (mtVal == -2) {
            if (mergeUf == null) mergeUf = new int[cells];
            else if (mtPeakV == null) mtPeakV = new int[cells];
            else if (mtPeakCand == null) mtPeakCand = new int[cells];
            else {
                mtDone = new boolean[cells];
                mtVal = bk.size() - 1;
                mtJ = 0;
                mtI = 0;
            }
            if (pause(CHECK_EVERY)) return false;
        }
        int[] peakV = mtPeakV;
        int[] peakCand = mtPeakCand;
        boolean[] done = mtDone;
        while (mtVal >= 0) {
            int[] bucket = bk.get(mtVal);
            while (mtJ < bucket.length) {
                int c = bucket[mtJ++];
                mergeUf[c] = c;
                peakV[c] = v[c];
                peakCand[c] = candOf[c];
                done[c] = true;
                for (int[] d : OFF26) {
                    int n = nb(c, d[0], d[1], d[2]);
                    if (n < 0 || !done[n]) continue;
                    int ra = findCell(c), rb = findCell(n);
                    if (ra == rb) continue;
                    int ca = peakCand[ra], cb = peakCand[rb];
                    if (ca >= 0 && cb >= 0 && ca != cb) {
                        int lower = Math.min(peakV[ra], peakV[rb]);
                        int sv = v[c];
                        int drop = Math.max(p.saddleMinUnits, lower * p.saddlePercent / 100);
                        if (sv >= lower - drop || sv * 100 >= lower * p.plateauBandPercent) propose(ca, cb, sv);
                    }
                    // The merged component keeps the higher peak (ties: lower candidate id).
                    int pv, pc;
                    if (peakV[ra] > peakV[rb] || (peakV[ra] == peakV[rb] && better(ca, cb))) {
                        pv = peakV[ra];
                        pc = ca;
                    } else {
                        pv = peakV[rb];
                        pc = cb;
                    }
                    int root = Math.min(ra, rb), other = Math.max(ra, rb);
                    mergeUf[other] = root;
                    peakV[root] = pv;
                    peakCand[root] = pc;
                }
                if (pause(27)) return false;
            }
            mtVal--;
            mtJ = 0;
        }
        // Overlap: inscribed spheres overlapping (d < 0.8 (ra + rb)), within one connected space.
        while (mtI < cands.size()) {
            int i = mtI++;
            Cand a = cands.get(i);
            for (int j = i + 1; j < cands.size(); j++) {
                Cand c = cands.get(j);
                long dx = cx(a.rep) - cx(c.rep), dy = cy(a.rep) - cy(c.rep), dz = cz(a.rep) - cz(c.rep);
                long d2 = dx * dx + dy * dy + dz * dz;
                long lhs = 90000L * d2;
                long r = (long) p.mergeOverlapPercent * (a.value + c.value);
                if (lhs < r * r && findCell(a.rep) == findCell(c.rep)) propose(a.id, c.id, Math.min(a.value, c.value));
            }
            if (pause(cands.size() - i)) return false;
        }
        mtPeakV = null;
        mtPeakCand = null;
        mtDone = null;
        applyMerges();
        return true;
    }

    /** Candidate merges: pair key (lower id << 32 | higher id) to the strongest saddle value seen for it. */
    private final java.util.HashMap<Long, Integer> proposals = new java.util.HashMap<>();

    private void propose(int a, int b, int saddle) {
        long k = a < b ? ((long) a << 32) | b : ((long) b << 32) | a;
        proposals.merge(k, saddle, Math::max);
    }

    /**
     * V1.1 §2.2's merge ceiling (2026-11-12: Hytale's caverns are overlapping fat pipes, and transitive merging
     * chained whole cave systems into one blob). Merges are taken strongest saddle first (ties by the pair's ids),
     * and refused when the merged group's span (the greatest distance between two of its maxima) would pass
     * {@code mergeSpanDiameters} times its mean peak diameter or {@code mergeSpanBlocks}, whichever is smaller.
     * Refused pairs stay separate chambers. Depends only on the values, so any survey order gives the same groups.
     */
    private void applyMerges() {
        List<long[]> order = new ArrayList<>();
        for (java.util.Map.Entry<Long, Integer> e : proposals.entrySet()) order.add(new long[] {e.getValue(), e.getKey()});
        proposals.clear();
        order.sort((x, y) -> x[0] != y[0] ? Long.compare(y[0], x[0]) : Long.compare(x[1], y[1]));
        java.util.HashMap<Integer, List<Cand>> members = new java.util.HashMap<>();
        for (long[] o : order) {
            int a = (int) (o[1] >>> 32), b = (int) o[1];
            int ra = find(groupUf, a), rb = find(groupUf, b);
            if (ra == rb) continue;
            List<Cand> ma = members.computeIfAbsent(ra, k -> new ArrayList<>(List.of(cands.get(k))));
            List<Cand> mb = members.computeIfAbsent(rb, k -> new ArrayList<>(List.of(cands.get(k))));
            long sumV = 0;
            for (Cand c : ma) sumV += c.value;
            for (Cand c : mb) sumV += c.value;
            // Mean peak diameter in blocks: 2 x value / 3 (values are chamfer units, 3 per block).
            double meanDiameter = 2.0 * sumV / (3.0 * (ma.size() + mb.size()));
            double limit = Math.min(p.mergeSpanDiameters * meanDiameter, p.mergeSpanBlocks);
            long limit2 = (long) Math.floor(limit * limit);
            long span2 = 0;
            for (Cand x : ma) for (Cand y : ma) span2 = Math.max(span2, dist2(x.rep, y.rep));
            for (Cand x : mb) for (Cand y : mb) span2 = Math.max(span2, dist2(x.rep, y.rep));
            for (Cand x : ma) for (Cand y : mb) span2 = Math.max(span2, dist2(x.rep, y.rep));
            if (span2 > limit2) continue;
            union(groupUf, a, b);
            int root = find(groupUf, a);
            List<Cand> all = new ArrayList<>(ma);
            all.addAll(mb);
            members.remove(ra);
            members.remove(rb);
            members.put(root, all);
        }
    }


    private static boolean better(int ca, int cb) {
        if (ca < 0) return false;
        if (cb < 0) return true;
        return ca < cb;
    }

    private int findCell(int a) {
        return find(mergeUf, a);
    }

    private void makeGroups() {
        groups.clear();
        TreeMap<Integer, Group> byRoot = new TreeMap<>();
        for (Cand c : cands) {
            int r = find(groupUf, c.id);
            Group g = byRoot.get(r);
            if (g == null) {
                g = new Group();
                byRoot.put(r, g);
            }
            g.members.add(c);
        }
        groups.addAll(byRoot.values());
        for (Group g : groups) setPeak(g);
    }

    private static void setPeak(Group g) {
        g.peak = null;
        for (Cand c : g.members) {
            if (g.peak == null || c.value > g.peak.value) g.peak = c;
        }
        g.peakValue = g.peak.value;
    }

    /**
     * Watershed growth from each group's maxima (V1.1 §2.2 step 4): downhill only, a cell being taken from a
     * neighbour with a higher field value, or an equal one within {@link NetworkParams#growLevelBlocks} of the last
     * step down. So a tunnel of even width leading out of a chamber stops the flood after 2 blocks, however wide.
     * Floods also stop where two meet, and at the growth stop (a share of the peak).
     */
    private int grStage;
    private int grVal;
    private int grJ;
    private int grI;
    private boolean grChanged;
    private boolean[] grContested;
    private int[] grLevel;

    /** Starts a new growth (the next call of {@link #grow} begins from scratch). */
    private void growReset() {
        grStage = 0;
    }

    /** One growth, resumable: true when finished. */
    private boolean grow() {
        if (grStage == 0) {
            if (!fillPaced(label, -1)) return false;
            grContested = new boolean[cells];
            grStage = -1;
            if (pause(CHECK_EVERY)) return false;
        }
        if (grStage == -1) {
            grLevel = new int[cells];
            for (int gi = 0; gi < groups.size(); gi++) {
                Group g = groups.get(gi);
                g.cells.clear();
                for (Cand c : g.members) for (int cell : c.cells) label[cell] = gi;
            }
            grVal = bk.size() - 1;
            grJ = 0;
            grChanged = false;
            grStage = 1;
            if (pause(cells / 4 + 1)) return false;
        }
        if (grStage == 1) {
            boolean[] contested = grContested;
            int[] level = grLevel;
            while (grVal >= 1) {
                int val = grVal;
                int[] bucket = bk.get(val);
                // One pass over the bucket; passes repeat while one changed something (as "while (changed)").
                while (grJ < bucket.length) {
                    int c = bucket[grJ++];
                    if (label[c] >= 0 || contested[c] || wide[c]) {
                        if (pause(1)) return false;
                        continue;
                    }
                    int found = -1;
                    boolean multi = false;
                    int run = Integer.MAX_VALUE;
                    for (int[] d : OFF26) {
                        int n = nb(c, d[0], d[1], d[2]);
                        if (n < 0 || label[n] < 0) continue;
                        int vn = valueOf(n);
                        int r;
                        if (vn > val) r = 0;
                        else if (vn == val && level[n] < p.growLevelBlocks) r = level[n] + 1;
                        else continue;
                        if (found < 0) found = label[n];
                        else if (found != label[n]) multi = true;
                        if (r < run) run = r;
                    }
                    if (multi) {
                        contested[c] = true;
                    } else if (found >= 0 && val * 100 >= groups.get(found).peakValue * p.growStopPercent) {
                        label[c] = found;
                        level[c] = run;
                        grChanged = true;
                    }
                    if (pause(27)) return false;
                }
                if (grChanged) {
                    grChanged = false;
                    grJ = 0;
                    continue;
                }
                grVal--;
                grJ = 0;
            }
            grI = 0;
            grStage = 2;
        }
        if (grStage == 2) {
            while (grI < cells) {
                int i = grI++;
                if (label[i] >= 0) groups.get(label[i]).cells.add(i);
                if (pause(1)) return false;
            }
            grContested = null;
            grLevel = null;
            grStage = 3;
        }
        return true;
    }

    private boolean isRidge(int c) {
        int vc = v[c];
        for (int[] d : Chamfer.FORWARD) {
            int a = nb(c, d[0], d[1], d[2]), b = nb(c, -d[0], -d[1], -d[2]);
            if (a < 0 || b < 0 || kind[a] == OUT || kind[b] == OUT) continue;
            int va = valueOf(a), vb = valueOf(b);
            if (vc >= va && vc >= vb && (vc > va || vc > vb)) return true;
        }
        return false;
    }

    private int valueOf(int i) {
        return kind[i] == FILLED ? 0 : v[i];
    }

    private int cgStage;
    private int cgRound;
    private int cgGi;
    private int cgI;
    private boolean cgSplit;
    private List<Group> cgNext;

    /**
     * Elongation classes (V1.1 §2.3), with one round of splitting long uneven groups into their maxima. Resumable:
     * growth, then each group's class, round by round; then the last growth and the wide-tunnel cells.
     */
    private boolean classifyGroups() {
        while (true) {
            switch (cgStage) {
                case 0:
                    makeGroups();
                    cgRound = 0;
                    growReset();
                    cgStage = 1;
                    if (pause(cands.size() + 1)) return false;
                    break;
                case 1:
                    if (!grow()) return false;
                    cgSplit = false;
                    cgNext = new ArrayList<>();
                    cgGi = 0;
                    cgStage = 2;
                    break;
                case 2:
                    while (cgGi < groups.size()) {
                        Group g = groups.get(cgGi++);
                        classifyOne(g);
                        if (pause(g.cells.size() + g.members.size())) return false;
                    }
                    groups.clear();
                    groups.addAll(cgNext);
                    cgNext = null;
                    growReset();
                    if (cgSplit && cgRound < 1) {
                        cgRound++;
                        cgStage = 1;
                    } else {
                        cgStage = 3;
                    }
                    break;
                case 3:
                    if (!grow()) return false;
                    cgI = 0;
                    cgStage = 4;
                    break;
                default:
                    // Wide-tunnel cells are tunnel space, never a chamber.
                    while (cgI < cells) {
                        int i = cgI++;
                        if (wide[i] && label[i] >= 0) wide[i] = false;
                        if (pause(1)) return false;
                    }
                    return true;
            }
        }
    }

    /** One group's elongation class (V1.1 §2.3): kept as a chamber or hall, made wide tunnel, or split. */
    private void classifyOne(Group g) {
        Axes ax = new Axes();
        List<Integer> ridgeVals = new ArrayList<>();
        for (Cand c : g.members) {
            ax.add(cx(c.rep), cy(c.rep), cz(c.rep));
            ridgeVals.add(c.value);
        }
        for (int cell : g.cells) {
            if (candOf[cell] < 0 && isRidge(cell)) {
                ax.add(cx(cell), cy(cell), cz(cell));
                ridgeVals.add((int) v[cell]);
            }
        }
        ax.compute();
        double diam = 0;
        for (Cand c : g.members) diam += 2.0 * c.value / 3.0;
        diam /= g.members.size();
        double elong = ax.length() / Math.max(1.0, diam);
        if (elong < p.hallElongation) {
            g.hall = false;
            cgNext.add(g);
        } else if (elong < p.tunnelElongation) {
            g.hall = true;
            cgNext.add(g);
        } else if (spreadPercent(ridgeVals) <= p.tunnelSpreadPercent) {
            for (int cell : g.cells) wide[cell] = true;
        } else if (g.members.size() >= 2 && !g.noSplit) {
            cgSplit = true;
            for (Cand c : g.members) {
                Group one = new Group();
                one.members.add(c);
                one.noSplit = true;
                setPeak(one);
                cgNext.add(one);
            }
        } else {
            g.hall = true;
            cgNext.add(g);
        }
    }

    private static double spreadPercent(List<Integer> vals) {
        if (vals.isEmpty()) return 0;
        double m = 0;
        for (int x : vals) m += x;
        m /= vals.size();
        double s = 0;
        for (int x : vals) s += (x - m) * (x - m);
        s = Math.sqrt(s / vals.size());
        return m <= 0 ? 0 : 100.0 * s / m;
    }

    // ---------------------------------------------------------------------------------------------------
    // Skeleton: distance-ordered topology-preserving thinning (V1.1 §2.4)
    // ---------------------------------------------------------------------------------------------------

    private int mask(int c) {
        int m = 0;
        int x = cx(c), y = cy(c), z = cz(c);
        for (int dy = -1; dy <= 1; dy++)
            for (int dz = -1; dz <= 1; dz++)
                for (int dx = -1; dx <= 1; dx++) {
                    int xx = x + dx, yy = y + dy, zz = z + dz;
                    if (xx < 0 || yy < 0 || zz < 0 || xx >= nx || yy >= ny || zz >= nz) continue;
                    if (obj[idx(xx, yy, zz)]) m |= 1 << Simple3D.bit(dx, dy, dz);
                }
        return m;
    }

    private int degree(int c) {
        int k = 0;
        for (int[] d : OFF26) {
            int n = nb(c, d[0], d[1], d[2]);
            if (n >= 0 && obj[n]) k++;
        }
        return k;
    }

    private boolean deletable(int c) {
        return obj[c] && degree(c) > 1 && Simple3D.isSimple(mask(c));
    }

    /**
     * Space cells by field value, built once (cells in index order within a level). Thinning visits these instead
     * of scanning the whole grid per level: on a 5x5-chunk area the scans alone took seconds (headless self-test,
     * 2026-11-10).
     */
    private int[][] levels;
    private int[] levelSize;

    private int blStage;
    private int blI;
    private int[] blFill;

    /** Space cells by field value, in index order within a level: two passes over the grid, resumable. */
    private boolean buildLevels() {
        if (blStage == 0) {
            obj = new boolean[cells];
            levelSize = new int[p.cap + 1];
            blI = 0;
            blStage = 1;
        }
        if (blStage == 1) {
            while (blI < cells) {
                int i = blI++;
                obj[i] = kind[i] == SPACE;
                if (obj[i] && v[i] >= 0 && v[i] <= p.cap) levelSize[v[i]]++;
                if (pause(1)) return false;
            }
            levels = new int[p.cap + 1][];
            for (int lv = 0; lv <= p.cap; lv++) levels[lv] = new int[levelSize[lv]];
            blFill = new int[p.cap + 1];
            blI = 0;
            blStage = 2;
        }
        if (blStage == 2) {
            while (blI < cells) {
                int i = blI++;
                if (obj[i] && v[i] >= 0 && v[i] <= p.cap) levels[v[i]][blFill[v[i]]++] = i;
                if (pause(1)) return false;
            }
            blFill = null;
            blStage = 3;
        }
        return true;
    }

    /** Drops the cells no longer in the object from a level's list. */
    private void compact(int lv) {
        int[] l = levels[lv];
        int k = 0;
        for (int j = 0; j < levelSize[lv]; j++) {
            if (obj[l[j]]) l[k++] = l[j];
        }
        levelSize[lv] = k;
    }

    private int tlJ;
    private boolean tlChanged;

    /** One level's thinning, passes repeated until one deletes nothing; resumable. True when the level is done. */
    private boolean thinLevel(int lv) {
        if (lv < 0 || lv > p.cap) return true;
        int[] list = levels[lv];
        while (true) {
            while (tlJ < levelSize[lv]) {
                int c = list[tlJ++];
                if (obj[c] && deletable(c)) {
                    obj[c] = false;
                    tlChanged = true;
                }
                if (pause(27)) return false;
            }
            if (!tlChanged) break;
            tlChanged = false;
            tlJ = 0;
        }
        tlJ = 0;
        compact(lv);
        return true;
    }

    /** Final thinning: passes over every level, lowest first, until a pass deletes nothing. */
    private int finalLevel;
    private boolean finalChanged;
    private int tfJ;

    /** Final thinning, resumable within a level; true when thinning is done. */
    private boolean thinFinalGrain() {
        while (true) {
            int lv = finalLevel;
            int[] list = levels[lv];
            while (tfJ < levelSize[lv]) {
                int c = list[tfJ++];
                if (obj[c] && deletable(c)) {
                    obj[c] = false;
                    finalChanged = true;
                }
                if (pause(27)) return false;
            }
            tfJ = 0;
            compact(lv);
            if (++finalLevel <= p.cap) {
                if (pause(1)) return false;
                continue;
            }
            finalLevel = 0;
            if (!finalChanged) return true;
            finalChanged = false;
            if (pause(1)) return false;
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Skeleton graph
    // ---------------------------------------------------------------------------------------------------

    private int skStage;
    private int skI;
    private int[] skJuf;
    private List<Integer> skBranch;
    private boolean[] skUsed;

    /**
     * The skeleton graph: chamber nodes, junction clusters, end points, traced lines, loops. Each pass over the grid
     * is resumable; the cluster merging in between is one grain.
     */
    private boolean buildSkeletonGraph() {
        while (true) {
            switch (skStage) {
                case 0:
                    if (nodeOf == null) {
                        nodeOf = new int[cells];
                        if (pause(CHECK_EVERY)) return false;
                    }
                    if (!fillPaced(nodeOf, -1)) return false;
                    skI = 0;
                    skStage = 1;
                    if (pause(CHECK_EVERY)) return false;
                    break;
                case 1:
                    // Chambers: one node per group, owning the skeleton cells inside it.
                    while (skI < groups.size()) {
                        int gi = skI++;
                        Group g = groups.get(gi);
                        PNode n = new PNode();
                        n.type = NodeType.CHAMBER;
                        n.group = g;
                        n.cell = g.peak.rep;
                        pnodes.add(n);
                        for (int cell : g.cells) if (obj[cell]) nodeOf[cell] = pnodes.size() - 1;
                        if (pause(g.cells.size() + 1)) return false;
                    }
                    skJuf = new int[cells];
                    skBranch = new ArrayList<>();
                    skI = 0;
                    skStage = 2;
                    if (pause(CHECK_EVERY)) return false;
                    break;
                case 2:
                    // Junction clusters: branch cells.
                    while (skI < cells) {
                        int i = skI++;
                        if (obj[i] && nodeOf[i] < 0 && degree(i) >= 3) {
                            skBranch.add(i);
                            skJuf[i] = i;
                        }
                        if (pause(obj[i] ? 27 : 1)) return false;
                    }
                    // A grid-sized array: its own check of the slice.
                    skIsBranch = new boolean[cells];
                    skStage = 3;
                    if (pause(CHECK_EVERY)) return false;
                    break;
                case 3:
                    junctionNodes(skJuf, skBranch, skIsBranch);
                    skJuf = null;
                    skBranch = null;
                    skIsBranch = null;
                    skI = 0;
                    skStage = 4;
                    if (pause(cells / 8 + 1)) return false;
                    break;
                case 4:
                    // Endpoints.
                    while (skI < cells) {
                        int i = skI++;
                        if (obj[i] && nodeOf[i] < 0 && degree(i) == 1) {
                            PNode n = new PNode();
                            n.type = NodeType.DEAD_END;
                            n.cell = i;
                            classifyEnd(n);
                            pnodes.add(n);
                            nodeOf[i] = pnodes.size() - 1;
                            if (pause(200)) return false;
                        }
                        if (pause(obj[i] ? 27 : 1)) return false;
                    }
                    skUsed = new boolean[cells];
                    skI = 0;
                    skStage = 5;
                    if (pause(CHECK_EVERY)) return false;
                    break;
                case 5:
                    // Trace lines between node cells.
                    while (skI < cells) {
                        int i = skI++;
                        if (obj[i] && nodeOf[i] >= 0) {
                            traceFrom(i, skUsed);
                            if (pause(200)) return false;
                        }
                        if (pause(1)) return false;
                    }
                    skI = 0;
                    skStage = 6;
                    break;
                default:
                    // Loops with no node on them: give each a junction and trace again.
                    while (skI < cells) {
                        int i = skI++;
                        if (obj[i] && nodeOf[i] < 0 && !skUsed[i] && degree(i) == 2) {
                            PNode n = new PNode();
                            n.type = NodeType.JUNCTION;
                            n.cell = i;
                            pnodes.add(n);
                            nodeOf[i] = pnodes.size() - 1;
                            traceFrom(i, skUsed);
                            if (pause(200)) return false;
                        }
                        if (pause(obj[i] ? 27 : 1)) return false;
                    }
                    skUsed = null;
                    return true;
            }
        }
    }

    /** Grid-sized, all false: allocated a grain before {@link #junctionNodes} marks the branch cells in it. */
    private boolean[] skIsBranch;

    /** Branch cells joined into clusters, clusters within the junction merge distance joined: one junction each. */
    private void junctionNodes(int[] juf, List<Integer> branch, boolean[] isBranch) {
        for (int c : branch) isBranch[c] = true;
        for (int c : branch) {
            for (int[] d : OFF26) {
                int n = nb(c, d[0], d[1], d[2]);
                if (n >= 0 && isBranch[n]) union(juf, c, n);
            }
        }
        TreeMap<Integer, List<Integer>> clusters = new TreeMap<>();
        for (int c : branch) {
            int r = find(juf, c);
            List<Integer> l = clusters.get(r);
            if (l == null) {
                l = new ArrayList<>();
                clusters.put(r, l);
            }
            l.add(c);
        }
        // Merge clusters within the junction merge distance.
        List<List<Integer>> cl = new ArrayList<>(clusters.values());
        int[] cuf = new int[cl.size()];
        for (int k = 0; k < cuf.length; k++) cuf[k] = k;
        int[] reps = new int[cl.size()];
        for (int k = 0; k < cl.size(); k++) reps[k] = centroidCell(cl.get(k));
        long jm2 = (long) p.junctionMergeBlocks * p.junctionMergeBlocks;
        for (int a = 0; a < cl.size(); a++)
            for (int b = a + 1; b < cl.size(); b++)
                if (dist2(reps[a], reps[b]) <= jm2) union(cuf, a, b);
        TreeMap<Integer, List<Integer>> merged = new TreeMap<>();
        for (int k = 0; k < cl.size(); k++) {
            int r = find(cuf, k);
            List<Integer> l = merged.get(r);
            if (l == null) {
                l = new ArrayList<>();
                merged.put(r, l);
            }
            l.addAll(cl.get(k));
        }
        for (List<Integer> l : merged.values()) {
            Collections.sort(l);
            PNode n = new PNode();
            n.type = NodeType.JUNCTION;
            n.cell = centroidCell(l);
            pnodes.add(n);
            for (int c : l) nodeOf[c] = pnodes.size() - 1;
        }
    }

    private long dist2(int a, int b) {
        long dx = cx(a) - cx(b), dy = cy(a) - cy(b), dz = cz(a) - cz(b);
        return dx * dx + dy * dy + dz * dz;
    }

    private int centroidCell(List<Integer> l) {
        long sx = 0, sy = 0, sz = 0;
        for (int c : l) {
            sx += cx(c);
            sy += cy(c);
            sz += cz(c);
        }
        int n = l.size();
        long best = Long.MAX_VALUE;
        int rep = l.get(0);
        for (int c : l) {
            long dx = (long) cx(c) * n - sx, dy = (long) cy(c) * n - sy, dz = (long) cz(c) * n - sz;
            long d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < best) {
                best = d2;
                rep = c;
            }
        }
        return rep;
    }

    /** Entrance when sky is near; border (provisional) when the analysis ends near it. */
    private void classifyEnd(PNode n) {
        int r = v[n.cell] / 3 + 3;
        // Breadth-first through open cells (space and sky), up to r steps.
        List<Integer> frontier = new ArrayList<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        frontier.add(n.cell);
        seen.add(n.cell);
        for (int step = 0; step <= r && !frontier.isEmpty(); step++) {
            List<Integer> nextF = new ArrayList<>();
            for (int c : frontier) {
                if (kind[c] == SKY && n.skyCell < 0) n.skyCell = c;
                for (int[] d : OFF6) {
                    int m = nb(c, d[0], d[1], d[2]);
                    if (m < 0) {
                        n.border = true;
                        continue;
                    }
                    if (kind[m] == OUT || kind[m] == UNK || (flags[m] & FieldStore.PROVISIONAL) != 0) n.border = true;
                    if ((kind[m] == SPACE || kind[m] == SKY) && seen.add(m)) nextF.add(m);
                }
            }
            if (n.skyCell >= 0) break;
            frontier = nextF;
        }
        if (n.skyCell >= 0) n.type = NodeType.ENTRANCE;
    }

    private void traceFromNodes(boolean[] used) {
        for (int i = 0; i < cells; i++) {
            if (obj[i] && nodeOf[i] >= 0) traceFrom(i, used);
        }
    }

    private void traceFrom(int start, boolean[] used) {
        PNode from = pnodes.get(nodeOf[start]);
        for (int[] d : OFF26) {
            int n = nb(start, d[0], d[1], d[2]);
            if (n < 0 || !obj[n]) continue;
            if (nodeOf[n] >= 0) {
                // Two node cells touching: an edge of length 1 between different nodes, once per pair.
                if (nodeOf[n] != nodeOf[start] && start < n) {
                    PNode to = pnodes.get(nodeOf[n]);
                    if (!connectedDirect(from, to)) {
                        List<Integer> path = new ArrayList<>();
                        path.add(start);
                        path.add(n);
                        addEdge(from, to, path);
                    }
                }
                continue;
            }
            if (used[n]) continue;
            List<Integer> path = new ArrayList<>();
            path.add(start);
            int prev = start, cur = n;
            PNode end = null;
            while (true) {
                path.add(cur);
                if (nodeOf[cur] >= 0) {
                    end = pnodes.get(nodeOf[cur]);
                    break;
                }
                used[cur] = true;
                int next = -1;
                // Prefer a node cell next, then an unused line cell; face neighbours first.
                for (int[] e : OFF26) {
                    int m = nb(cur, e[0], e[1], e[2]);
                    if (m < 0 || !obj[m] || m == prev || m == start && path.size() < 3) continue;
                    if (nodeOf[m] >= 0 && m != start) {
                        next = m;
                        break;
                    }
                }
                if (next < 0) {
                    for (int[] e : OFF26) {
                        int m = nb(cur, e[0], e[1], e[2]);
                        if (m < 0 || !obj[m] || m == prev || used[m]) continue;
                        if (nodeOf[m] < 0) {
                            next = m;
                            break;
                        }
                    }
                }
                if (next < 0) {
                    // Back at the start (a loop), or a dead line.
                    for (int[] e : OFF26) {
                        int m = nb(cur, e[0], e[1], e[2]);
                        if (m == start && path.size() > 3) {
                            next = m;
                            break;
                        }
                    }
                }
                if (next < 0) break;
                prev = cur;
                cur = next;
            }
            if (end != null) addEdge(from, end, path);
        }
    }

    private boolean connectedDirect(PNode a, PNode b) {
        for (PEdge e : a.edges) {
            if (!e.removed && e.path.size() == 2 && (e.a == b || e.b == b)) return true;
        }
        return false;
    }

    private void addEdge(PNode a, PNode b, List<Integer> path) {
        PEdge e = new PEdge();
        e.a = a;
        e.b = b;
        e.path = path;
        a.edges.add(e);
        if (b != a) b.edges.add(e);
        pedges.add(e);
    }

    // ---------------------------------------------------------------------------------------------------
    // Clean-up: spurs, degree-2 junctions, short tunnels (V1.1 §2.4 "Prune", "Noise")
    // ---------------------------------------------------------------------------------------------------

    /**
     * V1.1 §2.4: a dead end is a place only as the end of a walkable tunnel at least {@code deadEndRunBlocks} long
     * outside every chamber's territory, and at least {@code deadEndChamberClear} blocks from any chamber. Otherwise
     * it's a spur of the chamber (a crevice, a bump in the wall, a ledge's lip) and is pruned into it.
     */
    private boolean realDeadEnd(PNode n, PEdge e) {
        List<Integer> path = e.path;
        boolean fromStart = path.get(0) == n.cell || e.a == n;
        int run = 0, walk = 0, counted = 0;
        int prev = -1;
        for (int k = 0; k < path.size(); k++) {
            int c = path.get(fromStart ? k : path.size() - 1 - k);
            if (label[c] >= 0) break;
            if (prev >= 0) run += Chamfer.weight(cx(prev) - cx(c), cy(prev) - cy(c), cz(prev) - cz(c));
            prev = c;
            counted++;
            int x = gx0 + cx(c), y = gy0 + cy(c), z = gz0 + cz(c);
            int reach = v[c] / 3 + p.playerHeight + 1;
            for (int d = 1; d <= reach; d++) {
                BlockInfo bi = view.info(x, y - d, z);
                if (bi == null) break;
                if (bi.blocksMovement) {
                    walk++;
                    break;
                }
            }
        }
        if ((run + 1) / 3 < p.deadEndRunBlocks) return false;
        if (walk * 2 < counted) return false;
        return !nearChamber(n.cell, p.deadEndChamberClear);
    }

    /** Any chamber territory within {@code r} cells of {@code cell} (a cube in the grid). */
    private boolean nearChamber(int cell, int r) {
        int x0 = cx(cell), y0 = cy(cell), z0 = cz(cell);
        for (int dz = -r; dz <= r; dz++) {
            int z = z0 + dz;
            if (z < 0 || z >= nz) continue;
            for (int dy = -r; dy <= r; dy++) {
                int y = y0 + dy;
                if (y < 0 || y >= ny) continue;
                for (int dx = -r; dx <= r; dx++) {
                    int x = x0 + dx;
                    if (x < 0 || x >= nx) continue;
                    if (label[idx(x, y, z)] >= 0) return true;
                }
            }
        }
        return false;
    }

    private int lengthBlocks(List<Integer> path) {
        int units = 0;
        for (int k = 1; k < path.size(); k++) {
            int a = path.get(k - 1), b = path.get(k);
            units += Chamfer.weight(cx(a) - cx(b), cy(a) - cy(b), cz(a) - cz(b));
        }
        return (units + 1) / 3;
    }

    private List<PEdge> live(PNode n) {
        List<PEdge> out = new ArrayList<>();
        for (PEdge e : n.edges) if (!e.removed) out.add(e);
        return out;
    }

    private int degreeOf(PNode n) {
        int d = 0;
        for (PEdge e : n.edges) {
            if (e.removed) continue;
            d += e.a == e.b ? 2 : 1;
        }
        return d;
    }

    private void removeEdge(PEdge e) {
        e.removed = true;
    }

    private boolean clStarted;
    private boolean clChanged;
    private int clGuard;
    /** The pass's loop (0 loops, 1 dead ends, 2 junctions, 3 short tunnels; 4 between passes) and its place. */
    private int clLoop;
    private int clI;
    private List<PEdge> clCopy;

    /**
     * Repeated passes until nothing changes: short loops, spurs and short dead ends, junctions left with one or two
     * edges, short tunnels into junctions. Resumable: each loop keeps its place, so a big graph's pass can pause.
     */
    private boolean cleanup() {
        if (!clStarted) {
            clStarted = true;
            clChanged = true;
            clGuard = 0;
            clLoop = 4;
        }
        while (true) {
            switch (clLoop) {
                case 4:
                    if (!(clChanged && clGuard++ < 10000)) return true;
                    clChanged = false;
                    clLoop = 0;
                    clI = 0;
                    break;
                case 0:
                    while (clI < pedges.size()) {
                        PEdge e = pedges.get(clI++);
                        int units = 1;
                        if (!e.removed && e.a == e.b) {
                            units += e.path.size();
                            if (lengthBlocks(e.path) < p.minLoopBlocks) {
                                removeEdge(e);
                                clChanged = true;
                            }
                        }
                        if (pause(units)) return false;
                    }
                    clLoop = 1;
                    clI = 0;
                    break;
                case 1:
                    while (clI < pnodes.size()) {
                        PNode n = pnodes.get(clI++);
                        if (n.removed) continue;
                        int units = 1;
                        if (n.type == NodeType.DEAD_END && !n.border) {
                            List<PEdge> es = live(n);
                            units += n.edges.size();
                            if (es.size() == 1) {
                                PEdge e = es.get(0);
                                PNode o = e.a == n ? e.b : e.a;
                                int base = e.a == n ? e.path.get(e.path.size() - 1) : e.path.get(0);
                                int len = lengthBlocks(e.path);
                                units += e.path.size();
                                boolean spur = o.type != NodeType.DEAD_END && len < v[base] / 3 + p.spurExtraBlocks;
                                if (spur || len < p.minDeadEndBlocks || !realDeadEnd(n, e)) {
                                    removeEdge(e);
                                    n.removed = true;
                                    clChanged = true;
                                }
                            } else if (es.isEmpty()) {
                                n.removed = true;
                                clChanged = true;
                            }
                        }
                        if (pause(units)) return false;
                    }
                    clLoop = 2;
                    clI = 0;
                    break;
                case 2:
                    while (clI < pnodes.size()) {
                        PNode n = pnodes.get(clI++);
                        if (n.removed || n.type != NodeType.JUNCTION) continue;
                        int deg = degreeOf(n);
                        List<PEdge> es = live(n);
                        int units = 1 + n.edges.size();
                        if (deg == 0) {
                            n.removed = true;
                            clChanged = true;
                        } else if (deg == 1) {
                            n.type = NodeType.DEAD_END;
                            classifyEnd(n);
                            units += 200;
                            clChanged = true;
                        } else if (deg == 2 && es.size() == 2) {
                            units += es.get(0).path.size() + es.get(1).path.size();
                            splice(n, es.get(0), es.get(1));
                            clChanged = true;
                        }
                        if (pause(units)) return false;
                    }
                    // A copy: absorb() adds edges while this loop runs (found by the headless self-test, 2026-11-10).
                    clCopy = new ArrayList<>(pedges);
                    clLoop = 3;
                    clI = 0;
                    if (pause(clCopy.size())) return false;
                    break;
                default:
                    while (clI < clCopy.size()) {
                        PEdge e = clCopy.get(clI++);
                        if (e.removed || e.a == e.b) continue;
                        if (lengthBlocks(e.path) >= p.minTunnelBlocks) {
                            if (pause(1 + e.path.size())) return false;
                            continue;
                        }
                        PNode j = null, keep = null;
                        if (e.a.type == NodeType.JUNCTION && (e.b.type != NodeType.JUNCTION || e.a.cell > e.b.cell)) {
                            j = e.a;
                            keep = e.b;
                        } else if (e.b.type == NodeType.JUNCTION) {
                            j = e.b;
                            keep = e.a;
                        }
                        if (j == null) continue;
                        int units = 1 + e.path.size();
                        for (PEdge o : j.edges) units += o.path.size();
                        absorb(j, keep, e);
                        clChanged = true;
                        if (pause(units)) return false;
                    }
                    clCopy = null;
                    clLoop = 4;
            }
        }
    }

    /** Joins a degree-2 junction's two edges into one. */
    private void splice(PNode j, PEdge e1, PEdge e2) {
        List<Integer> p1 = oriented(e1, j, false);
        List<Integer> p2 = oriented(e2, j, true);
        PNode a = e1.a == j ? e1.b : e1.a;
        PNode b = e2.a == j ? e2.b : e2.a;
        List<Integer> path = new ArrayList<>(p1);
        for (int k = 1; k < p2.size(); k++) path.add(p2.get(k));
        removeEdge(e1);
        removeEdge(e2);
        j.removed = true;
        addEdge(a, b, path);
    }

    /** The edge's path, ending at node n (atStart false) or starting at it (atStart true). */
    private static List<Integer> oriented(PEdge e, PNode n, boolean atStart) {
        List<Integer> path = new ArrayList<>(e.path);
        boolean startsAtN = e.a == n;
        if (atStart != startsAtN) Collections.reverse(path);
        return path;
    }

    /** Merges junction j into node keep along the short edge e. */
    private void absorb(PNode j, PNode keep, PEdge e) {
        List<Integer> shortPath = oriented(e, keep, true);
        removeEdge(e);
        for (PEdge o : live(j)) {
            PNode other = o.a == j ? o.b : o.a;
            List<Integer> rest = oriented(o, j, true);
            List<Integer> path = new ArrayList<>(shortPath);
            for (int k = 1; k < rest.size(); k++) path.add(rest.get(k));
            removeEdge(o);
            if (other == j) other = keep;
            addEdge(keep, other, path);
        }
        j.removed = true;
    }

    // ---------------------------------------------------------------------------------------------------
    // Attributes and ids (V1.1 §2.7)
    // ---------------------------------------------------------------------------------------------------

    private String nodeId(NodeType t, Pos at) {
        return world + ":" + Math.floorDiv(at.x, size) + ":" + Math.floorDiv(at.z, size) + ":" + t.id() + ":" + at;
    }

    private boolean nearBorder(int c, int r) {
        int x = cx(c), y = cy(c), z = cz(c);
        for (int dy = -r; dy <= r; dy++)
            for (int dz = -r; dz <= r; dz++)
                for (int dx = -r; dx <= r; dx++) {
                    int xx = x + dx, yy = y + dy, zz = z + dz;
                    if (xx < 0 || yy < 0 || zz < 0 || xx >= nx || yy >= ny || zz >= nz) return true;
                    int i = idx(xx, yy, zz);
                    if (kind[i] == OUT || kind[i] == UNK) return true;
                }
        return false;
    }

    private Network fnNet;
    private java.util.IdentityHashMap<PNode, Node> fnMade;
    private List<Edge> fnEdges;
    private int fnStage;
    private int fnI;

    /** The network: a node per live graph node, then surface stand-ins, then an edge per live line; resumable. */
    private boolean finish() {
        while (true) {
            switch (fnStage) {
                case 0:
                    fnNet = new Network();
                    fnMade = new java.util.IdentityHashMap<>();
                    fnI = 0;
                    fnStage = 1;
                    break;
                case 1:
                    while (fnI < pnodes.size()) {
                        PNode pn = pnodes.get(fnI);
                        if (pn.removed) {
                            fnI++;
                            continue;
                        }
                        if (fnFacts == null) {
                            fnFacts = startNode(pn);
                            if (pause(fnFacts.space.size() * 4 + 100)) return false;
                        }
                        if (!fnFacts.run()) return false;
                        Node n = fnFacts.done();
                        fnFacts = null;
                        fnI++;
                        fnMade.put(pn, n);
                        fnNet.add(n);
                        if (pause(100)) return false;
                    }
                    fnEdges = new ArrayList<>();
                    fnI = 0;
                    fnStage = 2;
                    break;
                case 2:
                    // Surface stand-ins outside entrances.
                    List<Edge> surfaceEdges = new ArrayList<>();
                    Network net = fnNet;
                    for (PNode pn : pnodes) {
                        if (pn.removed || pn.type != NodeType.ENTRANCE || pn.skyCell < 0) continue;
                        Node ent = fnMade.get(pn);
                        Pos out = standOn(pos(pn.skyCell));
                        Node sn = new Node(nodeId(NodeType.SURFACE, out), NodeType.SURFACE, out);
                        sn.floor = out;
                        sn.bounds.add(out.x, out.y, out.z);
                        sn.provisional = ent.provisional;
                        if (net.node(sn.id) == null) net.add(sn);
                        Edge e = new Edge(ent.id + "~" + sn.id, ent.id, sn.id, EdgeKind.SURFACE);
                        e.length = ent.pos.distance(out);
                        e.widthMin = e.widthMean = Math.max(1, (2 * v[pn.cell] + 1) / 3);
                        e.headingFrom = Compass.heading(out.x - ent.pos.x, out.z - ent.pos.z);
                        e.headingTo = e.headingFrom;
                        e.polyline.add(ent.pos);
                        e.polyline.add(out);
                        e.provisional = ent.provisional;
                        surfaceEdges.add(e);
                    }
                    fnSurface = surfaceEdges;
                    fnStage = 3;
                    if (pause(pnodes.size() * 20 + 1)) return false;
                    break;
                case 3:
                    while (fnI < pedges.size()) {
                        PEdge pe = pedges.get(fnI++);
                        if (pe.removed || pe.a.removed || pe.b.removed) continue;
                        fnEdges.add(makeEdge(pe, fnMade.get(pe.a), fnMade.get(pe.b)));
                        if (pause(pe.path.size() * 30 + 100)) return false;
                    }
                    fnStage = 4;
                    break;
                default:
                    List<Edge> edges = fnEdges;
                    edges.addAll(fnSurface);
                    edges.addAll(openings(edges));
                    Collections.sort(edges, (a, b) -> a.id.compareTo(b.id));
                    for (Edge e : edges) {
                        if (fnNet.edge(e.id) == null) fnNet.add(e);
                    }
                    for (Node n : fnNet.nodes()) Collections.sort(n.exits);
                    result = fnNet;
                    fnNet = null;
                    fnMade = null;
                    fnEdges = null;
                    fnSurface = null;
                    return true;
            }
        }
    }

    /**
     * Contact openings (V1.1 §2.4, 2026-11-12): two chambers whose floods meet over a shared face of at least
     * {@code openingMinCells} cells are joined by an {@code opening} edge: the skeleton's edge through the gap
     * becomes one, or a new edge is made when none joins them. Hytale's
     * caverns overlap far more often than tunnels join them. The edge sits at the face's centre; its width is the
     * face's waist (its highest field value). Chambers that lie side by side get kind {@code opening}; a stacked pair
     * (more of the face level than upright) gets a one-way {@code drop} from the upper to the lower.
     */
    private List<Edge> openings(List<Edge> existing) {
        java.util.IdentityHashMap<Group, Integer> gi = new java.util.IdentityHashMap<>();
        for (int k = 0; k < groups.size(); k++) gi.put(groups.get(k), k);
        java.util.HashMap<Integer, Node> chamberOf = new java.util.HashMap<>();
        for (PNode pn : pnodes) {
            if (pn.removed || pn.group == null || (pn.type != NodeType.CHAMBER && pn.type != NodeType.RAVINE)) continue;
            Integer g = gi.get(pn.group);
            Node n = fnMade.get(pn);
            if (g != null && n != null) chamberOf.put(g, n);
        }
        java.util.HashMap<String, List<Edge>> joined = new java.util.HashMap<>();
        for (Edge e : existing) {
            joined.computeIfAbsent(e.from + "|" + e.to, k -> new ArrayList<>()).add(e);
            joined.computeIfAbsent(e.to + "|" + e.from, k -> new ArrayList<>()).add(e);
        }
        // Per pair (lower label << 32 | higher): faces, upright faces, sum of x, y, z, waist, a cell on the face.
        java.util.TreeMap<Long, long[]> faces = new java.util.TreeMap<>();
        for (int c = 0; c < cells; c++) {
            int la = label[c];
            if (la < 0) continue;
            for (int f = 0; f < 3; f++) {
                int n = nb(c, f == 0 ? 1 : 0, f == 1 ? 1 : 0, f == 2 ? 1 : 0);
                if (n < 0) continue;
                int lb = label[n];
                if (lb < 0 || lb == la) continue;
                long key = la < lb ? ((long) la << 32) | lb : ((long) lb << 32) | la;
                long[] acc = faces.computeIfAbsent(key, k -> new long[] {0, 0, 0, 0, 0, 0, -1});
                acc[0]++;
                if (f == 1) acc[1]++;
                acc[2] += cx(c) + cx(n);
                acc[3] += cy(c) + cy(n);
                acc[4] += cz(c) + cz(n);
                int w = Math.max(v[c], v[n]);
                if (w > acc[5]) {
                    acc[5] = w;
                    acc[6] = c;
                }
            }
        }
        // A gap too short to be a tunnel (V1.1 §2.4's noise length) between two chambers is an opening too: their
        // floods stop at half their peaks' values, so a narrow waist between them may be no one's.
        java.util.HashSet<Node> chambers = new java.util.HashSet<>(chamberOf.values());
        for (Edge e : existing) {
            if (e.length >= p.noiseTunnelBlocks || e.kind == EdgeKind.DROP || e.kind == EdgeKind.CLIMB || e.kind == EdgeKind.SWIM) continue;
            Node a = fnNet.node(e.from), b = fnNet.node(e.to);
            if (a == null || b == null || !chambers.contains(a) || !chambers.contains(b)) continue;
            e.kind = EdgeKind.OPENING;
            if (e.portal == null && !e.polyline.isEmpty()) e.portal = e.polyline.get(e.polyline.size() / 2);
        }
        List<Edge> out = new ArrayList<>();
        for (java.util.Map.Entry<Long, long[]> e : faces.entrySet()) {
            long[] acc = e.getValue();
            if (acc[0] < p.openingMinCells) continue;
            Node a = chamberOf.get((int) (e.getKey() >>> 32)), b = chamberOf.get((int) (long) e.getKey());
            if (a == null || b == null) continue;
            Pos at = new Pos(gx0 + (int) Math.floorDiv(acc[2], 2 * acc[0]), gy0 + (int) Math.floorDiv(acc[3], 2 * acc[0]),
                gz0 + (int) Math.floorDiv(acc[4], 2 * acc[0]));
            boolean stacked = acc[1] * 2 > acc[0];
            List<Edge> direct = joined.get(a.id + "|" + b.id);
            if (direct != null) {
                // The skeleton already runs through the gap: side by side, that edge is the opening; stacked, it
                // keeps the drop or climb it was given.
                for (Edge d : direct) {
                    if (stacked || d.kind == EdgeKind.SWIM) continue;
                    d.kind = EdgeKind.OPENING;
                    d.portal = at;
                    d.widthMin = Math.max(d.widthMin, Math.max(1, (int) ((2 * acc[5] + 1) / 3)));
                }
                continue;
            }
            Node from = a, to = b;
            EdgeKind kind = EdgeKind.OPENING;
            if (stacked) {
                kind = EdgeKind.DROP;
                if (a.pos.y < b.pos.y) {
                    from = b;
                    to = a;
                }
            }
            Edge x = new Edge(from.id + "~" + to.id + "~" + at.x + "," + at.y + "," + at.z, from.id, to.id, kind);
            x.length = 0;
            x.widthMin = x.widthMean = Math.max(1, (int) ((2 * acc[5] + 1) / 3));
            x.headingFrom = Compass.heading(at.x - from.pos.x, at.z - from.pos.z);
            x.headingTo = Compass.heading(to.pos.x - at.x, to.pos.z - at.z);
            x.portal = at;
            x.polyline.add(from.pos);
            x.polyline.add(at);
            x.polyline.add(to.pos);
            x.provisional = from.provisional || to.provisional;
            if (stacked) x.drop = Math.max(0, from.pos.y - to.pos.y);
            out.add(x);
            joined.put(a.id + "|" + b.id, new ArrayList<>(List.of(x)));
            joined.put(b.id + "|" + a.id, new ArrayList<>(List.of(x)));
        }
        return out;
    }

    private List<Edge> fnSurface;
    /** The node whose facts are being gathered, between grains. */
    private Facts fnFacts;

    /** Lowers a position to stand on the first filled cell below (within the band). */
    private Pos standOn(Pos at) {
        int y = at.y;
        for (int k = 0; k < p.surfaceBand + 4; k++) {
            BlockInfo below = view.info(at.x, y - 1, at.z);
            if (below == null || below.blocksMovement) break;
            y--;
        }
        return new Pos(at.x, y, at.z);
    }

    /** A graph node's network node and the space whose facts it gets; the facts are gathered by {@link Facts#run}. */
    private Facts startNode(PNode pn) {
        Pos at = pos(pn.cell);
        NodeType t = pn.type;
        Node n;
        if (pn.group != null) {
            Group g = pn.group;
            int rav = 0;
            for (int c : g.cells) if (ravine[c]) rav++;
            if (rav * 2 >= g.cells.size()) t = NodeType.RAVINE;
            n = new Node(nodeId(t, at), t, at);
            n.hall = g.hall;
            n.radius = g.peakValue / 3;
            return new Facts(n, shell(g), false);
        }
        n = new Node(nodeId(t, at), t, at);
        int r = Math.max(1, v[pn.cell] / 3);
        n.radius = r;
        List<Integer> around = new ArrayList<>();
        int x = cx(pn.cell), y = cy(pn.cell), z = cz(pn.cell);
        for (int dy = -r; dy <= r; dy++)
            for (int dz = -r; dz <= r; dz++)
                for (int dx = -r; dx <= r; dx++) {
                    int xx = x + dx, yy = y + dy, zz = z + dz;
                    if (xx < 0 || yy < 0 || zz < 0 || xx >= nx || yy >= ny || zz >= nz) continue;
                    int i = idx(xx, yy, zz);
                    if (kind[i] == SPACE && dx * dx + dy * dy + dz * dz <= r * r) around.add(i);
                }
        if (around.isEmpty()) around.add(pn.cell);
        return new Facts(n, around, pn.border);
    }

    /**
     * A chamber's whole space, for its facts: the flooded core (which stops at half the peak, so it never
     * reaches floor or walls) widened through unclaimed open cells to within the chamber's radius + 1 of any
     * of its maxima. Floor area, ceilings and the exposed walls come from this.
     */
    private boolean[] shellIn;

    private List<Integer> shell(Group g) {
        // One array for every chamber, cleared after use: a fresh grid-sized array per chamber made the final pass
        // slow on a big area.
        if (shellIn == null || shellIn.length != cells) shellIn = new boolean[cells];
        boolean[] in = shellIn;
        List<Integer> out = new ArrayList<>(g.cells);
        for (int c : out) in[c] = true;
        int gi = groups.indexOf(g);
        for (int k = 0; k < out.size(); k++) {
            int c = out.get(k);
            for (int[] d : OFF6) {
                int m = nb(c, d[0], d[1], d[2]);
                if (m < 0 || in[m] || kind[m] != SPACE || (label[m] >= 0 && label[m] != gi)) continue;
                boolean near = false;
                for (Cand cand : g.members) {
                    long r = cand.value / 3 + 1;
                    if (dist2(m, cand.rep) <= r * r) {
                        near = true;
                        break;
                    }
                }
                if (!near) continue;
                in[m] = true;
                out.add(m);
            }
        }
        for (int c : out) in[c] = false;
        Collections.sort(out);
        return out;
    }

    /**
     * A node's facts from its space (bounds, axes, exposed walls, fluids, environment, floor, ceilings, depth),
     * gathered a cell at a time so a big chamber spreads over grains; the same sums in the same order either way.
     */
    private final class Facts {
        final Node n;
        final List<Integer> space;
        final boolean border;
        int k;
        final Axes ax = new Axes();
        final TreeMap<Integer, Integer> envCount = new TreeMap<>();
        Pos best;
        long bestD = Long.MAX_VALUE;
        int ceilMin = Integer.MAX_VALUE, ceilMax = 0, floorArea = 0;

        Facts(Node n, List<Integer> space, boolean border) {
            this.n = n;
            this.space = space;
            this.border = border;
        }

        /** Gathers until done (true) or the slice asks to pause (false). */
        boolean run() {
            while (k < space.size()) {
                int c = space.get(k++);
                int x = gx0 + cx(c), y = gy0 + cy(c), z = gz0 + cz(c);
                n.bounds.add(x, y, z);
                ax.add(x, y, z);
                if ((flags[c] & FieldStore.PROVISIONAL) != 0) n.provisional = true;
                for (int[] d : OFF6) {
                    BlockInfo b = view.info(x + d[0], y + d[1], z + d[2]);
                    if (b != null && b.blocksMovement) n.exposed.merge(b.key, 1, Integer::sum);
                    int nbIdx = nb(c, d[0], d[1], d[2]);
                    if (nbIdx < 0 || kind[nbIdx] == OUT || kind[nbIdx] == UNK) n.provisional = true;
                }
                int fl = view.fluid(x, y, z);
                if (fl != 0) n.fluids.merge(view.source().fluids().key(fl), 1, Integer::sum);
                SectionData s = view.sectionAt(x, y, z);
                if (s != null) {
                    int e = s.env[s.index(Math.floorMod(x, size), Math.floorMod(y, size), Math.floorMod(z, size))];
                    if (e != 0) envCount.merge(e, 1, Integer::sum);
                }
                int units = 10;
                BlockInfo below = view.info(x, y - 1, z);
                if (below != null && below.blocksMovement) {
                    floorArea++;
                    int h = 0;
                    while (h < 64) {
                        BlockInfo above = view.info(x, y + h, z);
                        if (above == null || above.blocksMovement) break;
                        h++;
                    }
                    units += h;
                    ceilMin = Math.min(ceilMin, h);
                    ceilMax = Math.max(ceilMax, h);
                    Pos f = new Pos(x, y, z);
                    long d2 = f.dist2(n.pos);
                    if (d2 < bestD || (d2 == bestD && f.compareTo(best) < 0)) {
                        bestD = d2;
                        best = f;
                    }
                }
                if (pause(units)) return false;
            }
            return true;
        }

        /** The node, with its facts set. */
        Node done() {
            if (best == null) best = floorBelow(n.pos);
            n.floor = best;
            n.floorArea = floorArea;
            n.ceilingMin = floorArea == 0 ? 0 : ceilMin;
            n.ceilingMax = ceilMax;
            ax.compute();
            n.axes[0] = ax.extent[0];
            n.axes[1] = ax.extent[1];
            n.axes[2] = ax.extent[2];
            int envBest = 0, envN = 0;
            for (java.util.Map.Entry<Integer, Integer> e : envCount.entrySet()) {
                if (e.getValue() > envN) {
                    envN = e.getValue();
                    envBest = e.getKey();
                }
            }
            n.environment = envBest == 0 ? null : view.source().environments().key(envBest);
            int g = grounds.ground(n.pos.x, n.pos.z);
            n.depth = (g == Heightmap.NONE || g == Heightmap.UNKNOWN) ? 0 : Math.max(0, g - n.pos.y);
            if (border) n.provisional = true;
            return n;
        }
    }

    /** The open cell just above the first filled cell below, within a few blocks; null if none. */
    private Pos floorBelow(Pos at) {
        for (int k = 0; k < 12; k++) {
            BlockInfo b = view.info(at.x, at.y - k - 1, at.z);
            if (b == null) return null;
            if (b.blocksMovement) return new Pos(at.x, at.y - k, at.z);
        }
        return null;
    }

    private Edge makeEdge(PEdge pe, Node a, Node b) {
        List<Integer> path = pe.path;
        int n = path.size();
        int walk = 0, wet = 0, climbCells = 0, crawl = 0, wideN = 0, hazard = 0, rav = 0;
        boolean prov = a.provisional || b.provisional;
        int sumW = 0, minW = Integer.MAX_VALUE, sumV = 0;
        int[] floorY = new int[n];
        for (int k = 0; k < n; k++) {
            int c = path.get(k);
            int x = gx0 + cx(c), y = gy0 + cy(c), z = gz0 + cz(c);
            int vc = v[c];
            sumV += vc;
            int w = Math.max(1, (2 * vc + 1) / 3);
            sumW += w;
            minW = Math.min(minW, w);
            if ((flags[c] & FieldStore.WET) != 0) wet++;
            if (nearFlag(c, Math.max(1, vc / 3), FieldStore.HAZARD)) hazard++;
            if ((flags[c] & FieldStore.PROVISIONAL) != 0 || nearBorder(c, 1)) prov = true;
            if (wide[c]) wideN++;
            if (ravine[c]) rav++;
            int r = vc / 3;
            int reach = r + p.playerHeight + 1;
            int fy = Integer.MIN_VALUE;
            for (int d = 1; d <= reach; d++) {
                BlockInfo bi = view.info(x, y - d, z);
                if (bi == null) break;
                if (bi.blocksMovement) {
                    fy = y - d;
                    break;
                }
            }
            floorY[k] = fy == Integer.MIN_VALUE ? y - 1 : fy;
            if (fy != Integer.MIN_VALUE) {
                walk++;
                int clear = 0;
                for (int h = 1; h <= p.playerHeight; h++) {
                    BlockInfo bi = view.info(x, fy + h, z);
                    if (bi == null || bi.blocksMovement) break;
                    clear++;
                }
                if (clear < p.playerHeight) crawl++;
            }
            if (nearFlag(c, Math.max(1, r), FieldStore.CLIMB)) climbCells++;
        }
        Pos pa = pos(path.get(0)), pb = pos(path.get(n - 1));
        int horiz = (int) Math.round(Math.sqrt((double) (pb.x - pa.x) * (pb.x - pa.x) + (double) (pb.z - pa.z) * (pb.z - pa.z)));
        int vert = pb.y - pa.y;
        EdgeKind kind;
        boolean flip = false;
        if (wet * 100 >= n * p.wetPercent) {
            kind = EdgeKind.SWIM;
        } else if (walk * 2 < n) {
            if (Math.abs(vert) >= 2 * Math.max(1, horiz)) {
                if (climbCells * 4 >= n) {
                    kind = EdgeKind.CLIMB;
                } else {
                    kind = EdgeKind.DROP;
                    flip = vert > 0;
                }
            } else {
                kind = EdgeKind.TUNNEL;
            }
        } else if (crawl * 2 >= n) {
            kind = EdgeKind.CRAWL;
        } else if (wideN * 2 >= n || sumV >= p.chamberMin * n) {
            kind = EdgeKind.WIDE_TUNNEL;
        } else {
            kind = EdgeKind.TUNNEL;
        }
        Node from = a, to = b;
        List<Integer> ordered = path;
        int[] fys = floorY;
        if (flip) {
            from = b;
            to = a;
            ordered = new ArrayList<>(path);
            Collections.reverse(ordered);
            fys = new int[n];
            for (int k = 0; k < n; k++) fys[k] = floorY[n - 1 - k];
        }
        Pos mid = pos(ordered.get(n / 2));
        Edge e = new Edge(from.id + "~" + to.id + "~" + mid, from.id, to.id, kind);
        e.length = lengthBlocks(ordered);
        e.widthMin = minW;
        e.widthMean = (sumW + n / 2) / n;
        e.wet = wet * 100 >= n * p.edgeWetFlagPercent;
        e.hazard = hazard > 0;
        e.provisional = prov;
        e.ravine = rav * 2 >= n;
        for (int k = 1; k < n; k++) {
            int d = fys[k] - fys[k - 1];
            if (d > 0) e.climb += d;
            else e.drop -= d;
            e.steepestStep = Math.max(e.steepestStep, Math.abs(d));
        }
        // Falls (playtest 2026-11-16): where the floor gives out under the path and comes back lower, or steps down
        // at once, by FALL_BLOCKS or more. floorY is the cell below the path where no floor was within reach.
        boolean[] floored = new boolean[n];
        for (int k = 0; k < n; k++) {
            int c = ordered.get(k);
            int x = gx0 + cx(c), y = gy0 + cy(c), z = gz0 + cz(c);
            floored[k] = hasFloor(x, y, z, v[c] / 3 + p.playerHeight + 1);
        }
        falls(ordered, fys, floored, false, e.dropAt, e.dropBy);
        falls(ordered, fys, floored, true, e.backDropAt, e.backDropBy);
        int look = Math.min(4, n - 1);
        Pos s0 = pos(ordered.get(0)), s1 = pos(ordered.get(look));
        Pos t0 = pos(ordered.get(n - 1 - look)), t1 = pos(ordered.get(n - 1));
        e.headingFrom = Compass.heading(s1.x - s0.x, s1.z - s0.z);
        e.headingTo = Compass.heading(t1.x - t0.x, t1.z - t0.z);
        for (int k = 0; k < n; k += Math.max(1, p.polylineStep)) e.polyline.add(pos(ordered.get(k)));
        if ((n - 1) % Math.max(1, p.polylineStep) != 0) e.polyline.add(pos(ordered.get(n - 1)));
        e.setBoundary(boundaryAlong(path));
        return e;
    }

    /** Falls along a path walked forward or backward: where the floor gives out, and how far down the next is. */
    private void falls(List<Integer> ordered, int[] fys, boolean[] floored, boolean back, List<Pos> at, List<Integer> by) {
        int n = ordered.size();
        int lastFloor = Integer.MIN_VALUE, gapStart = -1;
        for (int s = 0; s < n; s++) {
            int k = back ? n - 1 - s : s;
            if (!floored[k]) {
                if (gapStart < 0 && lastFloor != Integer.MIN_VALUE) gapStart = k;
                continue;
            }
            int fy = fys[k];
            if (lastFloor != Integer.MIN_VALUE && lastFloor - fy >= Edge.FALL_BLOCKS) {
                at.add(pos(ordered.get(gapStart >= 0 ? gapStart : k)));
                by.add(lastFloor - fy);
            }
            lastFloor = fy;
            gapStart = -1;
        }
    }

    /** A floor (a movement-blocking block) within {@code reach} below the cell. */
    private boolean hasFloor(int x, int y, int z, int reach) {
        for (int d = 1; d <= reach; d++) {
            BlockInfo bi = view.info(x, y - d, z);
            if (bi == null) return false;
            if (bi.blocksMovement) return true;
        }
        return false;
    }

    /**
     * The walls along a skeleton path: from each path cell, out along the six axes to the first movement-blocking
     * block within the cell's radius plus one; each wall block counted once, by key.
     */
    private Map<String, Integer> boundaryAlong(List<Integer> path) {
        Map<String, Integer> counts = new java.util.HashMap<>();
        java.util.Set<Pos> seen = new java.util.HashSet<>();
        for (int c : path) {
            int x = gx0 + cx(c), y = gy0 + cy(c), z = gz0 + cz(c);
            int reach = v[c] / 3 + 1;
            for (int[] d : OFF6) {
                for (int s = 1; s <= reach; s++) {
                    int bx = x + d[0] * s, by = y + d[1] * s, bz = z + d[2] * s;
                    BlockInfo bi = view.info(bx, by, bz);
                    if (bi == null) break;
                    if (bi.blocksMovement) {
                        if (seen.add(new Pos(bx, by, bz))) counts.merge(bi.key, 1, Integer::sum);
                        break;
                    }
                }
            }
        }
        return counts;
    }

    /** Any cell within the tunnel's cross-section (a cube of radius r) carries the flag. */
    private boolean nearFlag(int c, int r, int flag) {
        int x = cx(c), y = cy(c), z = cz(c);
        for (int dy = -r; dy <= r; dy++)
            for (int dz = -r; dz <= r; dz++)
                for (int dx = -r; dx <= r; dx++) {
                    int xx = x + dx, yy = y + dy, zz = z + dz;
                    if (xx < 0 || yy < 0 || zz < 0 || xx >= nx || yy >= ny || zz >= nz) continue;
                    if ((flags[idx(xx, yy, zz)] & flag) != 0) return true;
                }
        return false;
    }
}
