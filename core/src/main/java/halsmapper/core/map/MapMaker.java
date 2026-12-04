package halsmapper.core.map;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.describe.Fact;
import halsmapper.core.describe.SiteContext;
import halsmapper.core.describe.SiteDescriber;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.path.Route;
import halsmapper.core.util.Hash64;
import halsmapper.core.util.XorShift32;
import halsmapper.core.world.Heightmap;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The Treasure Map Maker (design V1.3): a route, overland and underground, as layered top-down sheets of data.
 * Sheet 1 is the overworld around the entrance (when the route starts above ground); the last sheet carries the
 * X. Only what lies within {@link Options#fog} blocks of the route is drawn (fog of map), side tunnels show
 * their first {@link Options#sideExit} blocks, and a {@code worn} or {@code decoy} map is made deterministically
 * from the hunt's id. Renderers ({@link MapPainter} for PNG, {@link Sheet#text()}) draw the result.
 */
public final class MapMaker {
    private MapMaker() {}

    public static final class Options {
        public int size = 48;
        public int margin = 8;
        public int fog = 6;
        public int band = 12;
        public int step = 6;
        public int maxSheets = 6;
        public int sideExit = 6;
        public int decoyLength = 24;
        /** {@code plain}, {@code worn} or {@code decoy} (V1.3 §3, "Difficulty"). */
        public String difficulty = "plain";
    }

    public static final class Input {
        /** The terrain: the live world, or a stitched survey's world. */
        public WorldView view;
        /** The network the route runs over; null for an overland-only map. */
        public Network net;
        /** The underground route; null for an overland-only map. */
        public Route route;
        /** The overland path, start to the entrance (OverlandPlanner's cells), or empty. */
        public final List<Pos> overland = new ArrayList<>();
        /** Where the X goes; the route's end when null. */
        public Pos treasure;
        /** The hunt's id: seeds {@code worn} and {@code decoy}. */
        public String seed = "";
        /** For landmark symbols; none drawn when null. */
        public SiteDescriber describer;
        public SiteContext ctx;
        /** For labels; labels are language keys when null. */
        public Lang lang;
    }

    /** The finished map. */
    public static final class TreasureMap {
        public final List<Sheet> sheets = new ArrayList<>();
        public final List<Pos> walk = new ArrayList<>();
        public String difficulty;
        /** The edge drawn as the decoy, or null. */
        public String decoyEdge;

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("difficulty", difficulty);
            if (decoyEdge != null) m.put("decoyEdge", decoyEdge);
            List<Object> s = new ArrayList<>();
            for (Sheet sh : sheets) s.add(sh.toJson());
            m.put("sheets", s);
            return m;
        }
    }

    // ---------------------------------------------------------------------------------------------------

    public static TreasureMap make(Input in, Options o) {
        TreasureMap map = new TreasureMap();
        map.difficulty = o.difficulty;
        Maker mk = new Maker(in, o, map);
        mk.run();
        return map;
    }

    /** Points from a to b, one block apart (a excluded, b included). */
    static void line(List<Pos> out, Pos a, Pos b) {
        int dx = b.x - a.x, dy = b.y - a.y, dz = b.z - a.z;
        int n = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        for (int t = 1; t <= n; t++) {
            out.add(new Pos(a.x + Math.round((float) dx * t / n), a.y + Math.round((float) dy * t / n), a.z + Math.round((float) dz * t / n)));
        }
    }

    private static final class Maker {
        final Input in;
        final Options o;
        final TreasureMap map;
        final Map<Long, Heightmap> heights = new HashMap<>();
        final List<Pos> walk;
        /** Stub and decoy points per sheet index, for fog and bounds. */
        final Map<Integer, List<Pos>> extra = new HashMap<>();
        final Map<Integer, List<Pos>> decoy = new HashMap<>();

        Maker(Input in, Options o, TreasureMap map) {
            this.in = in;
            this.o = o;
            this.map = map;
            this.walk = map.walk;
        }

        Heightmap heightmap(int x, int z) {
            int size = in.view.sectionSize();
            int cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size);
            long k = ((long) cx << 32) ^ (cz & 0xffffffffL);
            Heightmap h = heights.get(k);
            if (h == null) {
                h = Heightmap.of(in.view, cx, cz);
                heights.put(k, h);
            }
            return h;
        }

        int top(int x, int z) {
            return heightmap(x, z).topAt(x, z);
        }

        String fluidKey(int x, int y, int z) {
            int f = in.view.fluid(x, y, z);
            return f == 0 ? null : in.view.source().fluids().key(f);
        }

        static boolean lava(String fluid) {
            return fluid != null && fluid.toLowerCase(Locale.ROOT).contains("lava");
        }

        void run() {
            int overworldEnd = buildWalk();
            if (walk.isEmpty()) return;
            List<Bands.Segment> segs = Bands.slice(walk, overworldEnd, o.band, o.step, o.maxSheets);
            sideExits(segs);
            int total = segs.size();
            for (int s = 0; s < total; s++) map.sheets.add(sheet(segs, s, total));
        }

        /** Overland points (at the surface), then the route's polyline; returns how many points are above ground. */
        int buildWalk() {
            Pos last = null;
            for (Pos p : in.overland) {
                Pos q = surface(p);
                if (last == null) {
                    walk.add(q);
                } else {
                    List<Pos> seg = new ArrayList<>();
                    line(seg, last, q);
                    for (Pos s : seg) walk.add(surface(s));
                }
                last = q;
            }
            int overworldEnd = walk.size();
            if (in.route != null) {
                for (Pos p : in.route.polyline) {
                    if (last == null) {
                        walk.add(p);
                    } else if (!p.equals(last)) {
                        line(walk, last, p);
                    }
                    last = p;
                }
            }
            if (in.overland.isEmpty() && in.view != null) {
                // No overland legs: the route's first points under open sky are the overworld.
                int i = 0;
                while (i < walk.size() && uncovered(walk.get(i))) i++;
                overworldEnd = i;
            }
            return overworldEnd;
        }

        boolean uncovered(Pos p) {
            int t = top(p.x, p.z);
            if (t == Heightmap.UNKNOWN) return false;
            return t == Heightmap.NONE || p.y > t;
        }

        Pos surface(Pos p) {
            if (in.view == null) return p;
            int t = top(p.x, p.z);
            if (t == Heightmap.NONE || t == Heightmap.UNKNOWN) return p;
            return new Pos(p.x, t + 1, p.z);
        }

        int segmentOf(List<Bands.Segment> segs, int walkIndex) {
            for (int s = 0; s < segs.size(); s++) {
                if (walkIndex >= segs.get(s).from && walkIndex < segs.get(s).to) return s;
            }
            return segs.size() - 1;
        }

        int nearestWalk(Pos p) {
            int best = 0;
            long bd = Long.MAX_VALUE;
            for (int i = 0; i < walk.size(); i++) {
                long d = walk.get(i).dist2(p);
                if (d < bd) {
                    bd = d;
                    best = i;
                }
            }
            return best;
        }

        /** Side tunnels' first blocks, and the decoy (V1.3 §3), assigned to the sheet holding their node. */
        void sideExits(List<Bands.Segment> segs) {
            if (in.net == null || in.route == null) return;
            Set<String> onRoute = new HashSet<>(in.route.edges);
            List<Object[]> candidates = new ArrayList<>();
            for (String nid : in.route.nodes) {
                Node n = in.net.node(nid);
                if (n == null) continue;
                int sheet = segmentOf(segs, nearestWalk(n.pos));
                for (Edge e : in.net.edgesAt(nid)) {
                    if (onRoute.contains(e.id) || e.kind == EdgeKind.SURFACE) continue;
                    List<Pos> pts = oriented(e, nid);
                    List<Pos> stub = upTo(pts, o.sideExit);
                    list(extra, sheet).addAll(stub);
                    if (!e.hazard && e.kind != EdgeKind.SWIM) candidates.add(new Object[] {e.id + "|" + nid, pts, sheet, e.id});
                }
            }
            if (!"decoy".equals(o.difficulty) || candidates.isEmpty()) return;
            candidates.sort((a, b) -> ((String) a[0]).compareTo((String) b[0]));
            XorShift32 r = new XorShift32(Hash64.of(in.seed + ":decoy"));
            Object[] pick = candidates.get(r.below(candidates.size()));
            @SuppressWarnings("unchecked")
            List<Pos> pts = (List<Pos>) pick[1];
            List<Pos> d = new ArrayList<>();
            for (Pos p : upTo(pts, o.decoyLength)) {
                // Never through a hazard: stop before lava.
                if (lava(fluidKey(p.x, p.y, p.z)) || lava(fluidKey(p.x, p.y - 1, p.z))) break;
                d.add(p);
            }
            if (d.isEmpty()) return;
            map.decoyEdge = (String) pick[3];
            list(decoy, (Integer) pick[2]).addAll(d);
        }

        static List<Pos> list(Map<Integer, List<Pos>> m, int k) {
            List<Pos> l = m.get(k);
            if (l == null) {
                l = new ArrayList<>();
                m.put(k, l);
            }
            return l;
        }

        static List<Pos> oriented(Edge e, String from) {
            List<Pos> pts = new ArrayList<>(e.polyline);
            if (!e.from.equals(from)) java.util.Collections.reverse(pts);
            List<Pos> out = new ArrayList<>();
            Pos last = null;
            for (Pos p : pts) {
                if (last == null) out.add(p);
                else line(out, last, p);
                last = p;
            }
            return out;
        }

        /** The first points, up to {@code blocks} of walking. */
        static List<Pos> upTo(List<Pos> pts, int blocks) {
            List<Pos> out = new ArrayList<>();
            if (pts.isEmpty()) return out;
            Pos start = pts.get(0);
            for (Pos p : pts) {
                if (Math.max(Math.abs(p.x - start.x), Math.abs(p.z - start.z)) > blocks) break;
                out.add(p);
            }
            return out;
        }

        String label(String key, Object... args) {
            return in.lang == null ? key : in.lang.get(key, args);
        }

        Sheet sheet(List<Bands.Segment> segs, int s, int total) {
            Bands.Segment g = segs.get(s);
            List<Pos> route = new ArrayList<>(walk.subList(g.from, g.to));
            List<Pos> visible = new ArrayList<>(route);
            if (extra.containsKey(s)) visible.addAll(extra.get(s));
            if (decoy.containsKey(s)) visible.addAll(decoy.get(s));
            boolean last = s == total - 1;
            Pos treasure = in.treasure != null ? in.treasure : walk.get(walk.size() - 1);
            if (last) visible.add(treasure);
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            for (Pos p : visible) {
                minX = Math.min(minX, p.x);
                maxX = Math.max(maxX, p.x);
                minZ = Math.min(minZ, p.z);
                maxZ = Math.max(maxZ, p.z);
            }
            minX -= o.margin;
            maxX += o.margin;
            minZ -= o.margin;
            maxZ += o.margin;
            int span = Math.max(maxX - minX + 1, maxZ - minZ + 1);
            int scale = Math.max(1, (span + o.size - 1) / o.size);
            int x0 = (minX + maxX) / 2 - o.size * scale / 2;
            int z0 = (minZ + maxZ) / 2 - o.size * scale / 2;
            Sheet sh = new Sheet(s + 1, g.overworld, o.size, scale, x0, z0);
            sh.minY = g.minY;
            sh.maxY = g.maxY;
            sh.walkFrom = g.from;
            sh.walkTo = g.to;
            sh.title = label("map.sheet", "n", s + 1, "total", total) + (g.overworld ? label("map.overworld") : "");
            terrain(sh, visible);
            marks(sh, segs, s, total, route, treasure);
            return sh;
        }

        void terrain(Sheet sh, List<Pos> visible) {
            if (in.view == null) return;
            double reach = o.fog + sh.scale / 2.0;
            for (int gz = 0; gz < sh.size; gz++) {
                for (int gx = 0; gx < sh.size; gx++) {
                    int cx = sh.x0 + gx * sh.scale + sh.scale / 2, cz = sh.z0 + gz * sh.scale + sh.scale / 2;
                    Pos near = null;
                    long bd = Long.MAX_VALUE;
                    for (Pos p : visible) {
                        long dx = p.x - cx, dz = p.z - cz;
                        long d = dx * dx + dz * dz;
                        if (d < bd) {
                            bd = d;
                            near = p;
                        }
                    }
                    if (near == null || bd > reach * reach) continue;
                    sh.set(gx, gz, sh.overworld ? surfaceCell(sh, gx, gz) : caveCell(sh, gx, gz, near.y));
                }
            }
        }

        Terrain surfaceCell(Sheet sh, int gx, int gz) {
            int x = sh.x0 + gx * sh.scale + sh.scale / 2, z = sh.z0 + gz * sh.scale + sh.scale / 2;
            int t = top(x, z);
            if (t == Heightmap.NONE || t == Heightmap.UNKNOWN) return Terrain.BLANK;
            for (int y = t + 1; y <= t + 2; y++) {
                String f = fluidKey(x, y, z);
                if (f != null) return lava(f) ? Terrain.LAVA : Terrain.WATER;
            }
            BlockInfo b = in.view.info(x, t, z);
            if (b == null) return Terrain.BLANK;
            switch (b.cls) {
                case LEAVES:
                case WOOD:
                    return Terrain.TREES;
                case SAND:
                    return Terrain.SAND;
                case STONE:
                case ORE:
                    return Terrain.STONE;
                case SNOW:
                    return Terrain.SNOW;
                default:
                    return Terrain.GRASS;
            }
        }

        // Down further than up: a chamber's floor lies well below the route, which runs at its centre height.
        static final int[] DY = {0, -1, 1, -2, 2, -3, 3, -4, -5, -6, -7, -8};

        /** Floor, water or lava near the walk level in the cell's footprint; rock otherwise. */
        Terrain caveCell(Sheet sh, int gx, int gz, int wy) {
            int stride = Math.max(1, sh.scale / 3);
            boolean known = false, floor = false, water = false, lavaSeen = false;
            for (int dz = 0; dz < sh.scale; dz += stride) {
                for (int dx = 0; dx < sh.scale; dx += stride) {
                    int x = sh.x0 + gx * sh.scale + dx, z = sh.z0 + gz * sh.scale + dz;
                    for (int d : DY) {
                        int y = wy + d;
                        if (!in.view.isKnown(x, y, z)) continue;
                        known = true;
                        String f = fluidKey(x, y, z);
                        if (f != null && !in.view.isFilled(x, y, z)) {
                            if (lava(f)) lavaSeen = true;
                            else water = true;
                            break;
                        }
                        if (in.view.isOpen(x, y, z) && in.view.isFilled(x, y - 1, z)) {
                            floor = true;
                            break;
                        }
                    }
                }
            }
            if (lavaSeen) return Terrain.LAVA;
            if (water) return Terrain.WATER;
            if (floor) return Terrain.FLOOR;
            return known ? Terrain.ROCK : Terrain.BLANK;
        }

        void marks(Sheet sh, List<Bands.Segment> segs, int s, int total, List<Pos> route, Pos treasure) {
            // The route, one dot per cell it passes; a worn map leaves some runs out.
            List<int[]> cells = new ArrayList<>();
            for (Pos p : route) {
                int gx = sh.gx(p.x), gz = sh.gz(p.z);
                if (!sh.inside(gx, gz)) continue;
                int[] last = cells.isEmpty() ? null : cells.get(cells.size() - 1);
                if (last != null && last[0] == gx && last[1] == gz) continue;
                cells.add(new int[] {gx, gz});
            }
            boolean[] faded = new boolean[cells.size()];
            if ("worn".equals(o.difficulty) && cells.size() > 4) {
                XorShift32 r = new XorShift32(Hash64.of(in.seed + ":worn:" + sh.number));
                int i = 2;
                while (i < cells.size() - 2) {
                    if (r.below(5) == 0) {
                        int len = 2 + r.below(3);
                        for (int k = i; k < Math.min(i + len, cells.size() - 2); k++) faded[k] = true;
                        i += len + 2;
                    } else {
                        i++;
                    }
                }
            }
            for (int i = 0; i < cells.size(); i++) {
                sh.marks.add(new Sheet.Mark(cells.get(i)[0], cells.get(i)[1], faded[i] ? Symbol.FADED : Symbol.ROUTE, null));
            }
            if (decoy.containsKey(s)) {
                int lx = Integer.MIN_VALUE, lz = Integer.MIN_VALUE;
                for (Pos p : decoy.get(s)) {
                    int gx = sh.gx(p.x), gz = sh.gz(p.z);
                    if (!sh.inside(gx, gz) || (gx == lx && gz == lz)) continue;
                    lx = gx;
                    lz = gz;
                    if (sh.marksAt(gx, gz).isEmpty()) sh.marks.add(new Sheet.Mark(gx, gz, Symbol.DECOY, null));
                }
            }
            // Landmarks: each route node's most salient fact (V1.1 §4.1).
            if (in.describer != null && in.net != null && !sh.overworld) {
                SiteContext ctx = in.ctx != null ? in.ctx : new SiteContext();
                if (ctx.network == null) ctx.network = in.net;
                for (String nid : in.route.nodes) {
                    Node n = in.net.node(nid);
                    if (n == null) continue;
                    int wi = nearestWalk(n.pos);
                    if (wi < sh.walkFrom || wi >= sh.walkTo) continue;
                    Symbol sym = landmark(in.describer.facts(n, ctx));
                    int gx = sh.gx(n.pos.x), gz = sh.gz(n.pos.z);
                    if (sym != null && sh.inside(gx, gz)) sh.marks.add(new Sheet.Mark(gx, gz, sym, null));
                }
            }
            // Start, entrance, links between sheets, the X.
            Pos first = route.isEmpty() ? null : route.get(0);
            Pos lastP = route.isEmpty() ? null : route.get(route.size() - 1);
            if (s == 0 && first != null) put(sh, first, Symbol.START, label("map.start"));
            if (s > 0 && first != null) put(sh, first, Symbol.LINK_IN, label("map.link.from", "n", s));
            if (s < total - 1 && lastP != null) {
                Pos next = walk.get(segs.get(s + 1).from);
                if (sh.overworld) {
                    put(sh, lastP, Symbol.ENTRANCE, label("map.entrance", "n", s + 2));
                } else if (next.y < lastP.y) {
                    put(sh, lastP, Symbol.DOWN, label("map.link.down", "n", s + 2));
                } else {
                    put(sh, lastP, Symbol.UP, label("map.link.up", "n", s + 2));
                }
            }
            if (s == total - 1) put(sh, treasure, Symbol.TREASURE, label("map.treasure"));
        }

        static void put(Sheet sh, Pos p, Symbol sym, String label) {
            int gx = sh.gx(p.x), gz = sh.gz(p.z);
            gx = Math.max(0, Math.min(sh.size - 1, gx));
            gz = Math.max(0, Math.min(sh.size - 1, gz));
            sh.marks.add(new Sheet.Mark(gx, gz, sym, label));
        }

        Symbol landmark(List<Fact> facts) {
            for (Fact f : facts) {
                switch (f.kind) {
                    case POOL:
                        return Symbol.POOL;
                    case LANDMARK:
                        return Symbol.LANDMARK;
                    case FURNISHING:
                        return Symbol.CLUTTER;
                    case BLOCK: {
                        BlockInfo b = in.view == null ? null : in.view.blocks().byKey(f.key);
                        if (b == null) continue;
                        switch (b.cls) {
                            case ORE: return Symbol.ORE;
                            case LIGHT: return Symbol.LIGHT;
                            case CLUTTER:
                            case CONTAINER: return Symbol.CLUTTER;
                            default: continue;
                        }
                    }
                    default:
                        continue;
                }
            }
            return null;
        }
    }
}
