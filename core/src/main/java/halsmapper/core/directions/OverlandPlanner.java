package halsmapper.core.directions;

import halsmapper.core.geom.Compass;
import halsmapper.core.geom.Pos;
import halsmapper.core.world.Heightmap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Overland legs (design V1.2 §1.7). A coarse surface route over cells of 8 x 8 columns (A*, cost = distance +
 * slope + water; climbs steeper than one block per block are impassable, drops aren't), then the features along
 * it (rivers and streams, lakes, ridges and valleys, cliffs, forest edges, zone changes, landmarks), then legs:
 * one per feature followed or made for. It never looks into the sky: only ground and top heights.
 */
public final class OverlandPlanner {
    private OverlandPlanner() {}

    /** Tunables (defaults per V1.2 §1.7). */
    public static final class Params {
        public int cell = 8;
        /** Cells of margin around the start and end when searching. */
        public int margin = 6;
        /** At most this many cells on a side; longer trips are cut to a straight bearing. */
        public int maxSide = 160;
        public double slopeCost = 1;
        public double waterCost = 6;
        /** A drop of this many blocks or more between neighbouring cells is a cliff. */
        public int cliff = 6;
        /** Canopy: top stands this far above ground. */
        public int canopy = 3;
        /** Ridge and valley prominence along the leg. */
        public int prominence = 6;
        /** A landmark must stand this far above the ground around it. */
        public int tall = 12;
        /** How far a landmark can be seen from. */
        public int sight = 96;
        /** Legs end after this many cells (200 blocks). */
        public int maxLegCells = 25;
        /** Share of a leg's cells next to a river (or lake) for "follow the river". */
        public int followPercent = 60;
    }

    /** The coarse route and its legs. {@code found} is false when no way was found (the legs are then one bearing). */
    public static final class Plan {
        public final List<Pos> cells = new ArrayList<>();
        public final List<OverlandLeg> legs = new ArrayList<>();
        public int length;
        public boolean found;
    }

    private static final int UNKNOWN = Integer.MIN_VALUE;

    /** Plans from a surface position to another (usually a cave entrance's outside spot). */
    public static Plan plan(SurfaceSource s, Pos from, Pos to, Params p) {
        // At once: the surface is read as it's asked (it may wait on the world), never polled.
        Job j = new Job(s, from, to, p, false);
        while (!j.step()) {
            // a grain per call
        }
        return j.plan();
    }

    /**
     * {@link #plan} a grain at a time, for the game thread (the surface reads the world): the grid's cells a few at
     * a time, each surface read ({@link SurfaceSource#ready}) a grain of its own first; the water components; the
     * route search a bounded number of cells per grain; then the legs, retried after each read they turned out to
     * need. The same plan as at once.
     */
    public static final class Job {
        /** Grid cells sampled per grain, when their surface is ready. */
        static final int CELLS_PER_GRAIN = 64;
        /** Route search cells taken from the open list per grain. */
        static final int POPS_PER_GRAIN = 512;

        private final SurfaceSource s;
        private final Pos from, to;
        private final Params p;
        private Grid g;
        private int stage;
        private int cell;
        private Grid.Search search;
        private int[] path;
        private Plan plan;
        /** Ask {@link SurfaceSource#ready} before each read (the sliced path); false reads straight away. */
        private final boolean prepare;

        public Job(SurfaceSource s, Pos from, Pos to, Params p) {
            this(s, from, to, p, true);
        }

        private Job(SurfaceSource s, Pos from, Pos to, Params p, boolean prepare) {
            this.s = s;
            this.from = from;
            this.to = to;
            this.p = p;
            this.prepare = prepare;
        }

        /** One grain; true when the plan is ready. */
        public boolean step() {
            switch (stage) {
                case 0:
                    g = new Grid(from, to, p);
                    stage = 1;
                    return false;
                case 1: {
                    int n = g.w * g.h;
                    for (int k = 0; k < CELLS_PER_GRAIN && cell < n; k++) {
                        if (!g.sample(s, cell, prepare)) return false;
                        cell++;
                    }
                    if (cell < n) return false;
                    stage = 2;
                    return false;
                }
                case 2:
                    g.components();
                    search = g.search();
                    stage = 3;
                    return false;
                case 3:
                    if (search != null && !search.run(POPS_PER_GRAIN)) return false;
                    path = search == null ? null : search.path();
                    search = null;
                    if (path == null) {
                        plan = new Plan();
                        OverlandLeg leg = new OverlandLeg(from, to, flat(from, to));
                        leg.heading = Compass.heading(to.x - from.x, to.z - from.z);
                        plan.legs.add(leg);
                        plan.length = leg.length;
                        stage = 5;
                        return true;
                    }
                    stage = 4;
                    return false;
                case 4: {
                    // The legs read the surface again (landmarks, lines of sight): a read they need ends the grain,
                    // and they're worked out afresh on the next.
                    Plan attempt = new Plan();
                    attempt.found = true;
                    for (int c : path) attempt.cells.add(g.centre(c));
                    for (int i = 1; i < attempt.cells.size(); i++) attempt.length += flat(attempt.cells.get(i - 1), attempt.cells.get(i));
                    try {
                        g.legs(path, prepare ? new Ready(s) : s, attempt, from, to);
                    } catch (NotReady e) {
                        return false;
                    }
                    plan = attempt;
                    stage = 5;
                    return true;
                }
                default:
                    return true;
            }
        }

        /** The plan, once {@link #step} has answered true. */
        public Plan plan() {
            return plan;
        }
    }

    /** Thrown by {@link Ready} when the surface had to do work first. */
    private static final class NotReady extends RuntimeException {
        NotReady() {
            super("surface not ready", null, false, false);
        }
    }

    /** A surface that answers only what's ready; anything else makes it ready a step further and throws. */
    private static final class Ready implements SurfaceSource {
        private final SurfaceSource s;

        Ready(SurfaceSource s) {
            this.s = s;
        }

        private void need(int x, int z) {
            if (!s.ready(x, z)) throw new NotReady();
        }

        @Override public int ground(int x, int z) { need(x, z); return s.ground(x, z); }
        @Override public int top(int x, int z) { need(x, z); return s.top(x, z); }
        @Override public String surfaceFluid(int x, int z) { need(x, z); return s.surfaceFluid(x, z); }
        @Override public String zone(int x, int z) { need(x, z); return s.zone(x, z); }
        @Override public String biome(int x, int z) { need(x, z); return s.biome(x, z); }

        @Override
        public List<Landmark> landmarks(int minX, int minZ, int maxX, int maxZ) {
            if (!s.landmarksReady()) throw new NotReady();
            return s.landmarks(minX, minZ, maxX, maxZ);
        }
    }

    static int flat(Pos a, Pos b) {
        long dx = b.x - a.x, dz = b.z - a.z;
        return (int) Math.round(Math.sqrt((double) (dx * dx + dz * dz)));
    }

    private static final class Grid {
        final Params p;
        final int gx0, gz0, w, h;
        final int[] height;
        final boolean[] water;
        /** Water actually sampled at the surface (a River_* biome alone doesn't cost swimming). */
        final boolean[] wetCost;
        final boolean[] forest;
        final String[] zone;
        final boolean[] sea;
        final int[] tallTop;
        final int[] comp;
        final List<int[]> comps = new ArrayList<>();
        final int start, goal;

        private final int[][] samples;

        /** The grid's bounds and arrays; {@link #sample} fills each cell, then {@link #components}. */
        Grid(Pos from, Pos to, Params p) {
            this.p = p;
            int ax = Math.floorDiv(from.x, p.cell), az = Math.floorDiv(from.z, p.cell);
            int bx = Math.floorDiv(to.x, p.cell), bz = Math.floorDiv(to.z, p.cell);
            int x0 = Math.min(ax, bx) - p.margin, x1 = Math.max(ax, bx) + p.margin;
            int z0 = Math.min(az, bz) - p.margin, z1 = Math.max(az, bz) + p.margin;
            if (x1 - x0 + 1 > p.maxSide) x1 = x0 + p.maxSide - 1;
            if (z1 - z0 + 1 > p.maxSide) z1 = z0 + p.maxSide - 1;
            gx0 = x0;
            gz0 = z0;
            w = x1 - x0 + 1;
            h = z1 - z0 + 1;
            int n = w * h;
            height = new int[n];
            water = new boolean[n];
            wetCost = new boolean[n];
            forest = new boolean[n];
            zone = new String[n];
            sea = new boolean[n];
            tallTop = new int[n];
            comp = new int[n];
            Arrays.fill(comp, -1);
            samples = new int[][] {{p.cell / 2, p.cell / 2}, {p.cell / 4, p.cell / 4}, {3 * p.cell / 4, p.cell / 4},
                {p.cell / 4, 3 * p.cell / 4}, {3 * p.cell / 4, 3 * p.cell / 4}};
            start = index(ax, az);
            goal = index(bx, bz);
        }

        /**
         * Samples cell {@code i}. With {@code prepare}, only once the surface is ready at its sample points: false
         * (nothing kept) after the surface did a piece of work toward that instead.
         */
        boolean sample(SurfaceSource s, int i, boolean prepare) {
            int bxs = (gx0 + i % w) * p.cell, bzs = (gz0 + i / w) * p.cell;
            if (prepare) {
                for (int[] sm : samples) {
                    if (!s.ready(bxs + sm[0], bzs + sm[1])) return false;
                }
            }
            int wet = 0, trees = 0, maxTop = UNKNOWN;
            int centreGround = UNKNOWN;
            for (int k = 0; k < samples.length; k++) {
                int x = bxs + samples[k][0], z = bzs + samples[k][1];
                int gr = s.ground(x, z);
                if (gr == Heightmap.NONE || gr == Heightmap.UNKNOWN) continue;
                if (k == 0) centreGround = gr;
                if (s.surfaceFluid(x, z) != null) wet++;
                int t = s.top(x, z);
                if (t != Heightmap.NONE && t != Heightmap.UNKNOWN) {
                    if (t - gr > p.canopy) trees++;
                    if (t > maxTop) maxTop = t;
                }
            }
            height[i] = centreGround;
            String biome = centreGround == UNKNOWN ? null : s.biome(bxs + p.cell / 2, bzs + p.cell / 2);
            String zn = centreGround == UNKNOWN ? null : s.zone(bxs + p.cell / 2, bzs + p.cell / 2);
            wetCost[i] = wet >= 3;
            water[i] = wet >= 3 || (biome != null && biome.startsWith("River"));
            forest[i] = trees >= 3 || (biome != null && (biome.contains("Forest") || biome.contains("Woods")));
            sea[i] = isSea(biome) || isSea(zn);
            tallTop[i] = maxTop;
            zone[i] = biome != null ? family(biome) : zn;
            return true;
        }

        static boolean isSea(String name) {
            return name != null && (name.contains("Ocean") || name.contains("Sea"));
        }

        /** A biome's family: the name before the first underscore ("Forest_Oak" to "Forest"). */
        static String family(String biome) {
            int u = biome.indexOf('_');
            return u > 0 ? biome.substring(0, u) : biome;
        }

        /** A drop of a cliff's height between neighbouring cells that also runs along at least one side cell. */
        boolean cliffAt(int a, int b) {
            if (height[a] == UNKNOWN || height[b] == UNKNOWN || height[b] - height[a] > -p.cliff) return false;
            int ax = a % w, az = a / w, bx = b % w, bz = b / w;
            int dx = bx - ax, dz = bz - az;
            int[][] sides = {{-dz, dx}, {dz, -dx}};
            for (int[] sd : sides) {
                int sax = ax + sd[0], saz = az + sd[1], sbx = bx + sd[0], sbz = bz + sd[1];
                if (sax < 0 || saz < 0 || sbx < 0 || sbz < 0 || sax >= w || sbx >= w || saz >= h || sbz >= h) continue;
                int ha = height[saz * w + sax], hb = height[sbz * w + sbx];
                if (ha != UNKNOWN && hb != UNKNOWN && hb - ha <= -p.cliff) return true;
            }
            return false;
        }

        int index(int cx, int cz) {
            int gx = cx - gx0, gz = cz - gz0;
            if (gx < 0 || gz < 0 || gx >= w || gz >= h) return -1;
            return gz * w + gx;
        }

        Pos centre(int i) {
            int gx = i % w, gz = i / w;
            return new Pos((gx0 + gx) * p.cell + p.cell / 2, height[i] == UNKNOWN ? 0 : height[i] + 1, (gz0 + gz) * p.cell + p.cell / 2);
        }

        /** Water components (8-connected): {count, minX, minZ, maxX, maxZ, kind 0 stream / 1 river / 2 lake, sumX, sumZ}. */
        void components() {
            int[] stack = new int[w * h];
            for (int i = 0; i < w * h; i++) {
                if (!water[i] || comp[i] >= 0) continue;
                int id = comps.size();
                int[] c = {0, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, 0, 0, 0};
                int sp = 0;
                stack[sp++] = i;
                comp[i] = id;
                while (sp > 0) {
                    int cur = stack[--sp];
                    int x = cur % w, z = cur / w;
                    c[0]++;
                    c[1] = Math.min(c[1], x);
                    c[2] = Math.min(c[2], z);
                    c[3] = Math.max(c[3], x);
                    c[4] = Math.max(c[4], z);
                    c[6] += x;
                    c[7] += z;
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            int nx = x + dx, nz = z + dz;
                            if (nx < 0 || nz < 0 || nx >= w || nz >= h) continue;
                            int ni = nz * w + nx;
                            if (water[ni] && comp[ni] < 0) {
                                comp[ni] = id;
                                stack[sp++] = ni;
                            }
                        }
                    }
                }
                int bw = c[3] - c[1] + 1, bh = c[4] - c[2] + 1;
                if (Math.min(bw, bh) >= 3 && c[0] >= 9 && c[0] * 2 >= bw * bh) c[5] = 2;
                else if (Math.max(bw, bh) >= 4) c[5] = 1;
                else c[5] = 0;
                comps.add(c);
            }
        }

        /** The route search (A*), or null when the start or goal has no ground. */
        Search search() {
            if (start < 0 || goal < 0 || height[start] == UNKNOWN || height[goal] == UNKNOWN) return null;
            return new Search();
        }

        /** A* over the cells, resumable: {@link #run} takes a bounded number of cells from the open list. */
        final class Search {
            private final double[] g = new double[w * h];
            private final int[] came = new int[w * h];
            private final PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> {
                int c = Double.compare(a[0], b[0]);
                return c != 0 ? c : Double.compare(a[1], b[1]);
            });
            private boolean finished;

            Search() {
                Arrays.fill(g, Double.POSITIVE_INFINITY);
                Arrays.fill(came, -1);
                g[start] = 0;
                open.add(new double[] {heur(start), start});
            }

            /** Takes up to {@code pops} cells; true when the search is over. */
            boolean run(int pops) {
                while (!finished && !open.isEmpty()) {
                    if (pops-- <= 0) return false;
                    double[] e = open.poll();
                    int cur = (int) e[1];
                    if (e[0] > g[cur] + heur(cur) + 1e-9) continue;
                    if (cur == goal) {
                        finished = true;
                        break;
                    }
                    int x = cur % w, z = cur / w;
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dx == 0 && dz == 0) continue;
                            int nx = x + dx, nz = z + dz;
                            if (nx < 0 || nz < 0 || nx >= w || nz >= h) continue;
                            int ni = nz * w + nx;
                            if (height[ni] == UNKNOWN) continue;
                            double d = (dx != 0 && dz != 0) ? p.cell * 1.4142 : p.cell;
                            int dh = height[ni] - height[cur];
                            if (dh > d) continue;
                            double c = d + p.slopeCost * Math.abs(dh) + (wetCost[ni] ? p.waterCost * d : 0);
                            double ng = g[cur] + c;
                            if (ng < g[ni] - 1e-9) {
                                g[ni] = ng;
                                came[ni] = cur;
                                open.add(new double[] {ng + heur(ni), ni});
                            }
                        }
                    }
                }
                finished = true;
                return true;
            }

            /** The cells from start to goal, or null when there's no way. */
            int[] path() {
                if (Double.isInfinite(g[goal])) return null;
                List<Integer> rev = new ArrayList<>();
                for (int c = goal; c != -1; c = came[c]) rev.add(c);
                int[] out = new int[rev.size()];
                for (int i = 0; i < out.length; i++) out[i] = rev.get(rev.size() - 1 - i);
                return out;
            }
        }

        double heur(int i) {
            int dx = (i % w) - (goal % w), dz = (i / w) - (goal / w);
            return Math.sqrt((double) dx * dx + (double) dz * dz) * p.cell;
        }

        /** The water component next to (not under) a cell, preferring rivers; -1 when none. */
        int beside(int i) {
            int x = i % w, z = i / w;
            int best = -1;
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dz == 0) continue;
                    int nx = x + dx, nz = z + dz;
                    if (nx < 0 || nz < 0 || nx >= w || nz >= h) continue;
                    int c = comp[nz * w + nx];
                    if (c >= 0 && (best < 0 || c < best)) best = c;
                }
            }
            return best;
        }

        void legs(int[] path, SurfaceSource s, Plan plan, Pos from, Pos to) {
            int n = path.length;
            List<int[]> spans = new ArrayList<>();
            List<OverlandLeg.Until> untils = new ArrayList<>();
            int st = 0;
            int i = 1;
            while (i < n) {
                int a = path[i - 1], b = path[i];
                boolean crossing = water[b] && comps.get(comp[b])[5] != 2 && !water[a];
                OverlandLeg.Until why = null;
                if (forest[a] != forest[b]) why = forest[b] ? OverlandLeg.Until.FOREST_IN : OverlandLeg.Until.FOREST_OUT;
                else if (zone[a] != null && zone[b] != null && !zone[a].equals(zone[b])) why = OverlandLeg.Until.ZONE;
                else if (cliffAt(a, b)) why = OverlandLeg.Until.CLIFF;
                else if (i - st >= p.maxLegCells) why = OverlandLeg.Until.NONE;
                if (crossing) {
                    if (i - 1 > st) {
                        spans.add(new int[] {st, i - 1, 0});
                        untils.add(OverlandLeg.Until.NONE);
                    }
                    int j = i;
                    while (j + 1 < n && water[path[j + 1]]) j++;
                    spans.add(new int[] {i - 1, Math.min(j + 1, n - 1), 1});
                    untils.add(OverlandLeg.Until.NONE);
                    st = Math.min(j + 1, n - 1);
                    i = st + 1;
                    continue;
                }
                if (why != null && i - 1 > st) {
                    spans.add(new int[] {st, i, 0});
                    untils.add(why);
                    st = i;
                }
                i++;
            }
            if (st < n - 1 || spans.isEmpty()) {
                spans.add(new int[] {st, n - 1, 0});
                untils.add(OverlandLeg.Until.NONE);
            }
            for (int k = 0; k < spans.size(); k++) {
                int[] sp = spans.get(k);
                Pos a = k == 0 ? from : centre(path[sp[0]]);
                Pos b = k == spans.size() - 1 ? to : centre(path[sp[1]]);
                int len = 0;
                for (int q = sp[0] + 1; q <= sp[1]; q++) len += flat(centre(path[q - 1]), centre(path[q]));
                if (len == 0) len = flat(a, b);
                OverlandLeg leg = new OverlandLeg(a, b, len);
                leg.heading = Compass.heading(b.x - a.x, b.z - a.z);
                leg.until = untils.get(k);
                if (leg.until == OverlandLeg.Until.ZONE) {
                    leg.zoneFrom = zone[path[sp[1] - 1 < sp[0] ? sp[0] : sp[1] - 1]];
                    leg.zoneTo = zone[path[sp[1]]];
                }
                if (sp[2] == 1) {
                    leg.feature = OverlandLeg.Feature.CROSS;
                } else {
                    choose(leg, path, sp[0], sp[1], s);
                }
                plan.legs.add(leg);
            }
        }

        private void choose(OverlandLeg leg, int[] path, int a, int b, SurfaceSource s) {
            int cells = b - a + 1;
            // River or lake alongside for most of the leg.
            int[] besideCount = new int[comps.size()];
            for (int q = a; q <= b; q++) {
                int c = beside(path[q]);
                if (c >= 0) besideCount[c]++;
            }
            int bestComp = -1;
            for (int c = 0; c < comps.size(); c++) {
                if (besideCount[c] * 100 >= p.followPercent * cells && besideCount[c] >= 2
                    && (bestComp < 0 || besideCount[c] > besideCount[bestComp])) bestComp = c;
            }
            if (bestComp >= 0) {
                int[] c = comps.get(bestComp);
                if (c[5] == 2) {
                    leg.feature = OverlandLeg.Feature.LAKE;
                    leg.sea = seaComp(bestComp);
                    int cx = (gx0 + c[6] / c[0]) * p.cell + p.cell / 2, cz = (gz0 + c[7] / c[0]) * p.cell + p.cell / 2;
                    Pos mid = centre(path[(a + b) / 2]);
                    leg.heading = Compass.heading(mid.x - cx, mid.z - cz);
                } else {
                    leg.feature = OverlandLeg.Feature.RIVER;
                    leg.flow = flow(bestComp, path, a, b);
                }
                return;
            }
            Pos start = centre(path[a]);
            SurfaceSource.Landmark lm = landmark(s, start, leg.to);
            if (lm != null) {
                leg.feature = OverlandLeg.Feature.LANDMARK;
                leg.landmark = lm.name;
                leg.landmarkPos = lm.pos;
                return;
            }
            int hs = height[path[a]], he = height[path[b]];
            int max = Integer.MIN_VALUE, min = Integer.MAX_VALUE;
            for (int q = a; q <= b; q++) {
                max = Math.max(max, height[path[q]]);
                min = Math.min(min, height[path[q]]);
            }
            if (cells < 3) return;
            if (max - Math.max(hs, he) >= p.prominence && max - hs >= p.prominence) {
                leg.feature = OverlandLeg.Feature.RIDGE;
            } else if (Math.min(hs, he) - min >= p.prominence && hs - min >= p.prominence) {
                leg.feature = OverlandLeg.Feature.VALLEY;
            } else if (hs - he >= p.cliff * 2 && cells <= 3) {
                leg.feature = OverlandLeg.Feature.CLIFF;
            }
        }

        private boolean seaComp(int c) {
            for (int i = 0; i < w * h; i++) {
                if (comp[i] == c && sea[i]) return true;
            }
            return false;
        }

        /** Downstream when the riverbed falls along the leg, upstream when it rises, "along" when level. */
        private String flow(int c, int[] path, int a, int b) {
            int ha = nearestBed(c, path[a]), hb = nearestBed(c, path[b]);
            if (ha == UNKNOWN || hb == UNKNOWN || ha == hb) return "along";
            return hb < ha ? "downstream" : "upstream";
        }

        private int nearestBed(int c, int cell) {
            int x = cell % w, z = cell / w;
            int best = UNKNOWN;
            long bd = Long.MAX_VALUE;
            for (int i = 0; i < w * h; i++) {
                if (comp[i] != c) continue;
                long dx = (i % w) - x, dz = (i / w) - z;
                long d = dx * dx + dz * dz;
                if (d < bd) {
                    bd = d;
                    best = height[i];
                }
            }
            return best;
        }

        /** The visible landmark ahead within sight, nearest the leg's end; port landmarks and tall columns. */
        private SurfaceSource.Landmark landmark(SurfaceSource s, Pos start, Pos end) {
            List<SurfaceSource.Landmark> cands = new ArrayList<>(s.landmarks(start.x - p.sight, start.z - p.sight, start.x + p.sight, start.z + p.sight));
            for (int i = 0; i < w * h; i++) {
                if (tallTop[i] == UNKNOWN || height[i] == UNKNOWN) continue;
                int around = Integer.MIN_VALUE;
                int x = i % w, z = i / w;
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dz == 0) continue;
                        int nx = x + dx, nz = z + dz;
                        if (nx < 0 || nz < 0 || nx >= w || nz >= h) continue;
                        int ni = nz * w + nx;
                        if (tallTop[ni] != UNKNOWN) around = Math.max(around, tallTop[ni]);
                    }
                }
                if (around == Integer.MIN_VALUE || tallTop[i] - around < p.tall) continue;
                Pos c = centre(i);
                String thing = forest[i] || tallTop[i] - height[i] > p.canopy ? "tree" : "rock";
                cands.add(new SurfaceSource.Landmark("tall:" + thing, new Pos(c.x, tallTop[i], c.z), tallTop[i]));
            }
            int dirX = end.x - start.x, dirZ = end.z - start.z;
            double dirLen = Math.sqrt((double) dirX * dirX + (double) dirZ * dirZ);
            SurfaceSource.Landmark best = null;
            long bestD = Long.MAX_VALUE;
            for (SurfaceSource.Landmark l : cands) {
                int lx = l.pos.x - start.x, lz = l.pos.z - start.z;
                double ll = Math.sqrt((double) lx * lx + (double) lz * lz);
                if (ll > p.sight || ll < p.cell || dirLen < 1) continue;
                double cos = (lx * (double) dirX + lz * (double) dirZ) / (ll * dirLen);
                if (cos < 0.7071) continue;
                if (!visible(s, start, l)) continue;
                long d = (long) (l.pos.x - end.x) * (l.pos.x - end.x) + (long) (l.pos.z - end.z) * (l.pos.z - end.z);
                if (d < bestD || (d == bestD && best != null && l.name.compareTo(best.name) < 0)) {
                    best = l;
                    bestD = d;
                }
            }
            return best;
        }

        /** The line from the eye (ground + 2) to the landmark's top clears the ground between, sampled every 4 blocks. */
        private boolean visible(SurfaceSource s, Pos start, SurfaceSource.Landmark l) {
            int eye = start.y + 1;
            int dx = l.pos.x - start.x, dz = l.pos.z - start.z;
            double len = Math.sqrt((double) dx * dx + (double) dz * dz);
            int steps = (int) (len / 4);
            // Stop a cell short of the landmark: its own body isn't in the way.
            int last = steps - (p.cell / 4) - 1;
            for (int k = 1; k <= last; k++) {
                double t = k / (double) steps;
                int x = start.x + (int) Math.round(dx * t), z = start.z + (int) Math.round(dz * t);
                int gr = s.ground(x, z);
                if (gr == Heightmap.NONE || gr == Heightmap.UNKNOWN) continue;
                double lineY = eye + (l.topY - eye) * t;
                if (gr >= lineY) return false;
            }
            return true;
        }
    }
}
