package halsmapper.core.hunt;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Pos;
import halsmapper.core.network.Node;
import halsmapper.core.path.Route;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the chest goes (design V1.2 §2.2): a floor spot in the site, against the wall farthest from where the
 * route arrives. Easy puts it in the open on that spot; Medium and Hard bury it one block under the floor (the
 * floor block over it stays its own kind), and Medium sets a mark on the floor above. The core only plans the
 * blocks; the adapter sets them and fills the chest.
 *
 * <p>On the game thread the search runs as a {@link Planner}, a layer of cells per grain, each section it reads a
 * grain of its own first; {@link #plan} runs the same planner at once.
 */
public final class TreasurePlacer {
    private TreasurePlacer() {}

    /** The blocks to set, chest first. Empty when the site has no usable floor spot. */
    public static List<BlockChange> plan(WorldView view, Node site, Route route, HuntMode mode, HuntSettings s) {
        Planner p = new Planner(view, site, route, mode, s);
        while (!p.step()) {
            // a grain per call
        }
        return p.result();
    }

    private static String key(WorldView v, Pos p) {
        BlockInfo b = v.info(p.x, p.y, p.z);
        return b == null ? null : b.key;
    }

    /** The route's last point outside the site's radius before it reaches the site: where the hunter comes in. */
    static Pos arrival(Route route, Node site) {
        List<Pos> pl = route.polyline;
        long r2 = (long) (site.radius + 1) * (site.radius + 1);
        for (int i = pl.size() - 1; i >= 0; i--) {
            if (pl.get(i).dist2(site.pos) > r2) return pl.get(i);
        }
        return pl.isEmpty() ? site.pos : pl.get(0);
    }

    /**
     * The route's first point inside the site's bounds (2 blocks of slack around, no higher than its top, as
     * {@code inSite}), or null when it never enters them or the site has none. 1.0.1 (HM-045, HM-D052): the
     * arrival can be outside the bounds (a route that comes in over a ledge), and a walk from there found no
     * cell inside the site; the walk is then tried again from here.
     */
    static Pos entry(Route route, Node site) {
        halsmapper.core.geom.Box b = site.bounds;
        if (b == null || b.isEmpty()) return null;
        for (Pos p : route.polyline) {
            if (p.x >= b.minX - 2 && p.x <= b.maxX + 2 && p.z >= b.minZ - 2 && p.z <= b.maxZ + 2 && p.y >= b.minY - 2 && p.y <= b.maxY) return p;
        }
        return null;
    }

    /** Easy's chest is in plain sight of the way in, within this many blocks (V1.2 §2.2). */
    public static final int SIGHT_BLOCKS = 12;

    /**
     * {@link #plan} a grain at a time (V1.2 §2.2, 2026-11-12: Easy's chest sat on a ledge, in sight of the way in
     * but nearly impossible to reach).
     *
     * <ol>
     *   <li>Reads the site's box a layer per grain: its radius + 4 around its peak, from 8 below its floor to 4
     *       above.</li>
     *   <li>Walks the floor from where the route arrives: standing cells (open, open above, filled below) joined by
     *       steps of at most one block up or down, so every cell reached can be walked back from (V1.1 §2.4's floor
     *       area that reaches the arrival exit). A ledge is never reached, so nothing is placed on one.</li>
     *   <li>The spot is a reached, dry cell beside a wall within the site's radius + 2. Easy wants it in plain
     *       sight from the way in (a clear line, within {@link #SIGHT_BLOCKS}): the farthest such, or none (the site
     *       gives way to the next). Medium and Hard take the farthest reached spot. Ties by position.</li>
     * </ol>
     */
    public static final class Planner {
        private final WorldView v;
        private final Node site;
        private final HuntMode mode;
        private final HuntSettings s;
        private final Pos mouth;
        /** Where the route first enters the site's bounds, for the second try ({@link TreasurePlacer#entry}); may be null. */
        private final Pos entry;
        private final int r;
        private final int box;
        private final int y0, y1;
        private int y;
        private final List<BlockChange> out = new ArrayList<>();
        private boolean done;
        private Pos spot;
        private int markIndex;
        private Occurs occurs;
        private String markKey;

        public Planner(WorldView v, Node site, Route route, HuntMode mode, HuntSettings s) {
            this.v = v;
            this.site = site;
            this.mode = mode;
            this.s = s;
            this.mouth = arrival(route, site);
            Pos in = entry(route, site);
            this.entry = in == null || in.equals(mouth) ? null : in;
            this.r = Math.max(site.radius, 2) + 2;
            this.box = r + 2;
            Pos c = site.floor != null ? site.floor : site.pos;
            int lo = Math.min(c.y, mouth.y), hi = Math.max(c.y, mouth.y);
            if (entry != null) {
                lo = Math.min(lo, entry.y);
                hi = Math.max(hi, entry.y);
            }
            this.y0 = lo - 8;
            this.y1 = hi + 4;
            this.y = y0 - 1;
        }

        /** One grain (a section read, a layer of the box, the walk, a layer of a mark's check); true when done. */
        public boolean step() {
            if (done) return true;
            if (spot == null) {
                if (y <= y1 + 1) {
                    int sx = site.pos.x, sz = site.pos.z;
                    int bx0 = Math.min(sx - box, mouth.x - 2), bx1 = Math.max(sx + box, mouth.x + 2);
                    int bz0 = Math.min(sz - box, mouth.z - 2), bz1 = Math.max(sz + box, mouth.z + 2);
                    if (entry != null) {
                        bx0 = Math.min(bx0, entry.x - 2);
                        bx1 = Math.max(bx1, entry.x + 2);
                        bz0 = Math.min(bz0, entry.z - 2);
                        bz1 = Math.max(bz1, entry.z + 2);
                    }
                    if (!v.prefetch(bx0, y, bz0, bx1, y, bz1)) return false;
                    y++;
                    return false;
                }
                spot = choose();
                if (spot == null) return done = true;
                if (!mode.buried()) {
                    out.add(new BlockChange(spot, s.container, key(v, spot), "chest"));
                    return done = true;
                }
                Pos floor = spot.offset(0, -1, 0);
                Pos chest = spot.offset(0, -2, 0);
                out.add(new BlockChange(chest, s.container, key(v, chest), "chest"));
                String floorKey = key(v, floor);
                out.add(new BlockChange(floor, floorKey, floorKey, "floor"));
                if (mode.treasure != HuntMode.Treasure.BURIED_MARK) return done = true;
                return false;
            }
            // Medium's mark: the first that doesn't occur within markClear blocks of the spot (V1.2 §2.6).
            if (occurs == null) {
                BlockTable t = v.blocks();
                while (markIndex < s.marks.size()) {
                    String k = s.marks.get(markIndex++);
                    BlockInfo b = t.byKey(k);
                    if (b == null) continue;
                    markKey = k;
                    occurs = new Occurs(v, spot, s.markClear, b.id);
                    return false;
                }
                return done = true;
            }
            if (!occurs.step()) return false;
            boolean found = occurs.found();
            occurs = null;
            if (found) return false;
            out.add(new BlockChange(spot, markKey, key(v, spot), "mark"));
            return done = true;
        }

        private boolean stands(int x, int y, int z) {
            return y > y0 && y <= y1 && v.isOpen(x, y, z) && v.isOpen(x, y + 1, z) && v.isFilled(x, y - 1, z) && v.fluid(x, y, z) == 0;
        }

        private boolean inBox(int x, int z) {
            int sx = site.pos.x, sz = site.pos.z;
            boolean nearSite = Math.abs(x - sx) <= box && Math.abs(z - sz) <= box;
            boolean nearMouth = Math.abs(x - mouth.x) <= 2 && Math.abs(z - mouth.z) <= 2;
            boolean nearEntry = entry != null && Math.abs(x - entry.x) <= 2 && Math.abs(z - entry.z) <= 2;
            return nearSite || nearMouth || nearEntry;
        }

        /** The standing cell nearest a point on the route (the arrival, or the entry): below it, or within 2 blocks around. */
        private Pos start(Pos mouth) {
            Pos best = null;
            long bestD = Long.MAX_VALUE;
            for (int dy = 2; dy >= -8; dy--)
                for (int dz = -2; dz <= 2; dz++)
                    for (int dx = -2; dx <= 2; dx++) {
                        int x = mouth.x + dx, yy = mouth.y + dy, z = mouth.z + dz;
                        if (!stands(x, yy, z)) continue;
                        Pos p = new Pos(x, yy, z);
                        long d = p.dist2(mouth);
                        if (d < bestD || (d == bestD && p.compareTo(best) < 0)) {
                            best = p;
                            bestD = d;
                        }
                    }
            return best;
        }

        /** Why the last choice came out as it did, for logs and tests: counts at each filter. */
        public String diag = "";

        /** From the arrival; when that finds no spot, again from where the route enters the site (1.0.1, HM-045). */
        private Pos choose() {
            Pos p = choose(mouth);
            if (p != null || entry == null) return p;
            String first = diag;
            p = choose(entry);
            diag = first + "; from the entry: " + diag;
            return p;
        }

        private Pos choose(Pos mouth) {
            Pos from = start(mouth);
            if (from == null) {
                diag = "no standing cell at " + mouth;
                return null;
            }
            java.util.HashSet<Pos> seen = new java.util.HashSet<>();
            java.util.ArrayDeque<Pos> q = new java.util.ArrayDeque<>();
            seen.add(from);
            q.add(from);
            int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            while (!q.isEmpty()) {
                Pos c = q.poll();
                for (int[] d : dirs) {
                    int x = c.x + d[0], z = c.z + d[1];
                    if (!inBox(x, z)) continue;
                    for (int dy = -1; dy <= 1; dy++) {
                        int yy = c.y + dy;
                        if (!stands(x, yy, z)) continue;
                        // Stepping up needs headroom over the cell left; stepping down, over the cell entered.
                        if (dy > 0 && !v.isOpen(c.x, c.y + 2, c.z)) continue;
                        if (dy < 0 && !v.isOpen(x, yy + 2, z)) continue;
                        Pos n = new Pos(x, yy, z);
                        if (seen.add(n)) q.add(n);
                    }
                }
            }
            Pos far = null, sight = null;
            long farD = -1, sightD = -1;
            int nIn = 0, nSite = 0, nWall = 0, nNear = 0;
            long r2 = (long) r * r;
            Pos eye = from.offset(0, 1, 0);
            for (Pos p : seen) {
                long ds = (long) (p.x - site.pos.x) * (p.x - site.pos.x) + (long) (p.z - site.pos.z) * (p.z - site.pos.z);
                if (ds > r2) continue;
                nIn++;
                if (!inSite(p)) continue;
                nSite++;
                if (!(v.isFilled(p.x + 1, p.y, p.z) || v.isFilled(p.x - 1, p.y, p.z) || v.isFilled(p.x, p.y, p.z + 1) || v.isFilled(p.x, p.y, p.z - 1))) continue;
                nWall++;
                if (p.dist2(eye) <= (long) SIGHT_BLOCKS * SIGHT_BLOCKS) nNear++;
                if (mode.buried() && !v.isFilled(p.x, p.y - 2, p.z)) continue;
                long d = p.dist2(mouth);
                if (d > farD || (d == farD && p.compareTo(far) < 0)) {
                    far = p;
                    farD = d;
                }
                if (!mode.buried() && p.dist2(eye) <= (long) SIGHT_BLOCKS * SIGHT_BLOCKS && clearLine(eye, p)
                    && (d > sightD || (d == sightD && p.compareTo(sight) < 0))) {
                    sight = p;
                    sightD = d;
                }
            }
            halsmapper.core.geom.Box b = site.bounds;
            diag = "arrival " + from + ", walked " + seen.size() + ", in radius " + nIn + ", in site " + nSite + " (bounds y "
                + (b == null || b.isEmpty() ? "none" : b.minY + ".." + b.maxY) + "), by a wall " + nWall + ", within "
                + SIGHT_BLOCKS + " " + nNear + ", in sight " + (sight == null ? 0 : 1);
            if (mode.buried()) return far;
            // Easy's chest is in plain sight of the way in (V1.2 §2.2, HM-D031): with no such spot, the site gives way
            // to the next (or a fixed site fails noSite).
            return sight;
        }

        /**
         * In the site's own space (2026-11-15: an Easy chest went 18 blocks above its chamber, near where the route
         * came in, and the note said "in the large, long chamber"): within its territory's bounds, 2 blocks of slack
         * around, and no higher than its top. A site with no bounds is judged by distance alone.
         */
        private boolean inSite(Pos p) {
            halsmapper.core.geom.Box b = site.bounds;
            if (b == null || b.isEmpty()) return true;
            return p.x >= b.minX - 2 && p.x <= b.maxX + 2 && p.z >= b.minZ - 2 && p.z <= b.maxZ + 2 && p.y >= b.minY - 2 && p.y <= b.maxY;
        }

        /** Every cell on the straight line between the two cells' centres is open (the end cells excepted). */
        private boolean clearLine(Pos a, Pos b) {
            double ax = a.x + 0.5, ay = a.y + 0.5, az = a.z + 0.5;
            double bx = b.x + 0.5, by = b.y + 0.5, bz = b.z + 0.5;
            double len = Math.sqrt((bx - ax) * (bx - ax) + (by - ay) * (by - ay) + (bz - az) * (bz - az));
            int steps = (int) Math.ceil(len * 3);
            for (int i = 1; i < steps; i++) {
                double t = (double) i / steps;
                int x = (int) Math.floor(ax + (bx - ax) * t), yy = (int) Math.floor(ay + (by - ay) * t), z = (int) Math.floor(az + (bz - az) * t);
                if ((x == a.x && yy == a.y && z == a.z) || (x == b.x && yy == b.y && z == b.z)) continue;
                if (!v.isOpen(x, yy, z)) return false;
            }
            return true;
        }

        /** The blocks to set, chest first, once {@link #step} has answered true. */
        public List<BlockChange> result() {
            return out;
        }

        /** The chosen standing spot (the chest's cell for Easy, the floor's top for a buried chest); null if none. */
        public Pos spot() {
            return spot;
        }
    }

    /** The first mark that doesn't occur within {@code markClear} blocks of the spot (V1.2 §2.6). */
    public static String mark(WorldView v, Pos at, HuntSettings s, BlockTable t) {
        for (String key : s.marks) {
            BlockInfo b = t.byKey(key);
            if (b == null) continue;
            if (!occurs(v, at, s.markClear, b.id)) return key;
        }
        return null;
    }

    /** True when block {@code id} occurs within {@code r} blocks of {@code at} (a cube). */
    public static boolean occurs(WorldView v, Pos at, int r, int id) {
        Occurs o = new Occurs(v, at, r, id);
        while (!o.step()) {
            // a grain per call
        }
        return o.found();
    }

    /** {@link #occurs} a grain at a time: a section read, or one layer of the cube. */
    public static final class Occurs {
        private final WorldView v;
        private final Pos at;
        private final int r, id;
        private int y;
        private boolean found;

        public Occurs(WorldView v, Pos at, int r, int id) {
            this.v = v;
            this.at = at;
            this.r = r;
            this.id = id;
            this.y = at.y - r;
        }

        /** True when finished (found, or the whole cube looked at). */
        public boolean step() {
            if (found || y > at.y + r) return true;
            if (!v.prefetch(at.x - r, y, at.z - r, at.x + r, y, at.z + r)) return false;
            for (int z = at.z - r; z <= at.z + r && !found; z++)
                for (int x = at.x - r; x <= at.x + r; x++)
                    if (v.block(x, y, z) == id) {
                        found = true;
                        break;
                    }
            y++;
            return found || y > at.y + r;
        }

        public boolean found() {
            return found;
        }
    }
}
