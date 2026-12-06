package halsmapper.core.describe;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Compass;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.path.GnaExport;
import halsmapper.core.path.PathFinder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Short descriptions of nodes and edges (design V1.1 §4): the shape, plus the top two other facts by salience.
 * Words come from {@code lang/<lang>/site.json}; block names from the block table's display names, lower-cased
 * mid-sentence. Deterministic: ties break by key.
 *
 * <p>Styles: {@code detailed} (shape and two facts) and {@code terse} (shape only). {@code riddle} is 1.2's;
 * until then it answers like {@code detailed}.
 */
public final class SiteDescriber {
    public static final String DETAILED = "detailed";
    public static final String TERSE = "terse";
    public static final String RIDDLE = "riddle";

    /** Score added to landmarks so they always come first. */
    static final double LANDMARK = 1e9;

    private final Lang lang;
    private final BlockTable blocks;
    private final DescriberConfig cfg;
    private final Eyecatch eyecatch;

    public SiteDescriber(Lang lang, BlockTable blocks) {
        this(lang, blocks, DescriberData.none());
    }

    /** With sizes and scores from {@code describer.json} (V1.1 §4.1a). */
    public SiteDescriber(Lang lang, BlockTable blocks, DescriberConfig cfg) {
        this.lang = lang;
        this.blocks = blocks;
        this.cfg = cfg;
        this.eyecatch = new Eyecatch();
    }

    /** With what catches the eye too (V1.1 §4.1). */
    public SiteDescriber(Lang lang, BlockTable blocks, DescriberData data) {
        this.lang = lang;
        this.blocks = blocks;
        this.cfg = data.config;
        this.eyecatch = data.eyecatch;
    }

    // ---------------------------------------------------------------------------------------------------
    // Salience
    // ---------------------------------------------------------------------------------------------------

    /** Every candidate fact except the shape, best first. */
    public List<Fact> facts(Node n, SiteContext ctx) {
        List<Fact> out = new ArrayList<>();
        long here = 0;
        for (int v : n.exposed.values()) here += v;
        long regionTotal = ctx.regionTotal();
        for (Map.Entry<String, Integer> e : n.exposed.entrySet()) {
            String key = e.getKey();
            int count = e.getValue();
            if (ctx.landmarks.contains(key)) {
                out.add(new Fact(Fact.Kind.LANDMARK, key, count, LANDMARK + count, null, cfg.tier("landmark")));
                continue;
            }
            if (count < cfg.distinctMinCells || here == 0) continue;
            double ratio;
            if (regionTotal == 0) {
                // Nothing to compare with, so no block can be told apart; an ore may be worth saying anyway.
                BlockInfo b = blocks.byKey(key);
                ratio = ctx.oresWithoutRegion && b != null && b.cls == BlockClass.ORE ? cfg.distinctRatio : 0;
            } else {
                Integer rc = ctx.region.get(key);
                double regionShare = Math.max(rc == null ? 0 : rc, 1) / (double) regionTotal;
                ratio = (count / (double) here) / regionShare;
            }
            if (ratio < cfg.distinctRatio) continue;
            double score = ratio * multiplier(key);
            out.add(new Fact(Fact.Kind.BLOCK, key, count, score, wall(n, key, ctx), cfg.tier("block")));
        }
        for (Map.Entry<String, Integer> e : n.fluids.entrySet()) {
            if (e.getValue() < cfg.poolMinCells) continue;
            double score = cfg.poolScore * (isLava(e.getKey()) ? cfg.lavaMultiplier : 1);
            out.add(new Fact(Fact.Kind.POOL, e.getKey(), e.getValue(), score, null, cfg.tier("pool")));
        }
        for (Map.Entry<String, Integer> e : n.furnishings.entrySet()) {
            String key = e.getKey();
            if (ctx.landmarks.contains(key)) {
                out.add(new Fact(Fact.Kind.LANDMARK, key, e.getValue(), LANDMARK + e.getValue(), null, cfg.tier("landmark")));
                continue;
            }
            BlockInfo b = blocks.byKey(key);
            Eyecatch.Entry ec = eyecatch.of(b);
            if (b != null && (b.cls == BlockClass.AIR || (b.cls == BlockClass.PLANT && ec == null))) continue;
            if (ec != null && ec.weight == 0) continue;
            int weight = ec == null ? Eyecatch.CLUTTER_WEIGHT : ec.weight;
            out.add(new Fact(Fact.Kind.FURNISHING, key, e.getValue(), weight * counted(e.getValue()), null,
                cfg.tier(weight > Eyecatch.CLUTTER_WEIGHT ? "eyecatch" : "furnishing")));
        }
        if (ctx.includeSpawners) {
            Map<String, Integer> sp = ctx.spawners.get(n.id);
            if (sp != null) {
                for (Map.Entry<String, Integer> e : sp.entrySet()) {
                    out.add(new Fact(Fact.Kind.SPAWNER, e.getKey(), e.getValue(), cfg.spawnerScore, null, cfg.tier("spawner")));
                }
            }
        }
        if (ctx.network != null && cfg.neighbourRule != 0) out = sharedLast(n, ctx.network, out);
        Collections.sort(out);
        return out;
    }

    /**
     * V1.1 §4.1, "Different from its neighbours": a block, pool or furnishing fact that a node one edge away also has
     * comes after every fact that isn't shared. Landmarks and spawners never move.
     */
    private List<Fact> sharedLast(Node n, Network net, List<Fact> facts) {
        List<Node> near = new ArrayList<>();
        for (Edge e : net.edgesAt(n.id)) {
            if (e == null) continue;
            Node other = net.node(n.id.equals(e.from) ? e.to : e.from);
            if (other != null && other != n && !near.contains(other)) near.add(other);
        }
        if (near.isEmpty()) return facts;
        List<Fact> out = new ArrayList<>(facts.size());
        for (Fact f : facts) {
            boolean shared = false;
            for (Node o : near) {
                if (sharedBy(o, f)) {
                    shared = true;
                    break;
                }
            }
            out.add(shared ? new Fact(f.kind, f.key, f.count, f.score, f.wall, f.tier + SHARED) : f);
        }
        return out;
    }

    /** Added to a shared fact's tier: after every one that isn't. */
    static final int SHARED = 1000;

    /** 1 + log2 of the count: eight skulls count four times one, not eight. */
    static double counted(int n) {
        return 1 + Math.log(Math.max(1, n)) / Math.log(2);
    }

    private boolean sharedBy(Node o, Fact f) {
        switch (f.kind) {
            case BLOCK: {
                Integer c = o.exposed.get(f.key);
                return c != null && c >= cfg.distinctMinCells;
            }
            case POOL: {
                Integer c = o.fluids.get(f.key);
                return c != null && c >= cfg.poolMinCells;
            }
            case FURNISHING: {
                Integer c = o.furnishings.get(f.key);
                return c != null && c > 0;
            }
            default:
                return false;
        }
    }

    private double multiplier(String key) {
        BlockInfo b = blocks.byKey(key);
        if (b == null) return 1;
        return b.cls == BlockClass.ORE || b.cls == BlockClass.LIGHT || b.cls == BlockClass.CONTAINER ? cfg.classMultiplier : 1;
    }

    private static boolean isLava(String fluidKey) {
        return fluidKey.toLowerCase(Locale.ROOT).contains("lava");
    }

    private static String wall(Node n, String key, SiteContext ctx) {
        if (ctx.locator == null) return null;
        Pos p = ctx.locator.where(n.id, key);
        if (p == null) return null;
        int dx = p.x - n.pos.x, dy = p.y - n.pos.y, dz = p.z - n.pos.z;
        double flat = Math.sqrt((double) dx * dx + (double) dz * dz);
        if (Math.abs(dy) > flat) return dy < 0 ? "floor" : "ceiling";
        return Compass.POINTS[Compass.point(Compass.heading(dx, dz))];
    }

    // ---------------------------------------------------------------------------------------------------
    // Nodes
    // ---------------------------------------------------------------------------------------------------

    public Description describe(Node n, SiteContext ctx, String style) {
        List<Fact> chosen = new ArrayList<>();
        chosen.add(new Fact(Fact.Kind.SHAPE, n.type.id(), 1, 0, null));
        String np = nounPhrase(n, true);
        if (TERSE.equals(style)) return new Description(sentence(np), chosen);
        List<Fact> top = top(n, ctx);
        chosen.addAll(top);
        String runs = runs(n, ctx.network);
        if (runs == null && top.isEmpty()) {
            String shaped = shapeWords(n, ctx.network);
            if (shaped != null) return new Description(sentence(np + shaped), chosen);
        }
        String with = with(top);
        return new Description(sentence(runs == null ? np + with : np + " " + runs + (with.isEmpty() ? "" : "," + with)), chosen);
    }

    /** A place's shape with its direction, for the start of a sentence that says more: "a long chamber running north to south". */
    public String lead(Node n, Network net) {
        String np = nounPhrase(n, true), runs = runs(n, net);
        if (runs != null) return np + " " + runs;
        String shaped = shapeWords(n, net);
        return shaped == null ? np : np + shaped;
    }

    /**
     * What sets a fork or a cave mouth apart when it has nothing else to say (HM-D072): "a fork: three ways, one
     * climbing" or "a cave mouth, open to the north". Null for other places.
     */
    private String shapeWords(Node n, Network net) {
        if (net == null) return null;
        if (n.type == NodeType.ENTRANCE) {
            for (Edge e : net.edgesAt(n.id)) {
                Node o = net.node(e.other(n.id));
                if (o == null || o.type != NodeType.SURFACE) continue;
                int dx = o.pos.x - n.pos.x, dz = o.pos.z - n.pos.z;
                if (dx == 0 && dz == 0) return lang.get("site.mouth.up");
                return lang.get("site.mouth.open", "dir", lang.get("dir." + Compass.POINTS[Compass.point(Compass.heading(dx, dz))]));
            }
            return null;
        }
        if (n.type != NodeType.JUNCTION) return null;
        int ways = 0, up = 0, down = 0;
        for (Edge e : net.edgesAt(n.id)) {
            List<Pos> pts = PathFinder.leg(net, e, e.from.equals(n.id));
            int dy = pts.get(pts.size() - 1).y - pts.get(0).y;
            ways++;
            if (dy >= 4) up++;
            else if (dy <= -4) down++;
        }
        if (ways < 2) return null;
        String slopes = (up > 0 ? lang.get("site.ways.up", "n", count(up)) : "") + (down > 0 ? lang.get("site.ways.down", "n", count(down)) : "");
        return lang.get("site.ways", "n", count(ways), "slopes", slopes);
    }

    private String count(int n) {
        return n == 1 ? lang.get("site.num.1") : number(n);
    }

    /** {@link #runs}: ways out closer together than this (flat) don't show which way a hall goes. */
    static final int RUNS_MIN = 8;

    /**
     * Which way a hall goes: "running north to south and sloping down" (1.0.1 playtest: the survey's halls are what a
     * player calls a tunnel, and only passages said their direction). Between its two ways out that are furthest apart,
     * the higher first when it slopes; with fewer, along its longer side. Null when it isn't a hall, or has no direction.
     */
    private String runs(Node n, Network net) {
        if (!n.hall) return null;
        List<Pos> ways = new ArrayList<>();
        if (net != null) {
            for (Edge e : net.edgesAt(n.id)) ways.add(PathFinder.leg(net, e, e.from.equals(n.id)).get(0));
        }
        Pos a = null, b = null;
        long far = (long) RUNS_MIN * RUNS_MIN - 1;
        for (int i = 0; i < ways.size(); i++) {
            for (int j = i + 1; j < ways.size(); j++) {
                long dx = ways.get(i).x - ways.get(j).x, dz = ways.get(i).z - ways.get(j).z;
                if (dx * dx + dz * dz <= far) continue;
                far = dx * dx + dz * dz;
                a = ways.get(i);
                b = ways.get(j);
            }
        }
        if (a == null) {
            if (n.bounds.isEmpty()) return null;
            int sx = n.bounds.sizeX(), sz = n.bounds.sizeZ();
            if (Math.max(sx, sz) < RUNS_MIN || 2 * Math.max(sx, sz) < 3 * Math.min(sx, sz)) return null;
            a = new Pos(0, 0, 0);
            b = sx > sz ? new Pos(1, 0, 0) : new Pos(0, 0, 1);
        }
        if (b.y > a.y) {
            Pos up = b;
            b = a;
            a = up;
        }
        int to = Compass.point(Compass.heading(b.x - a.x, b.z - a.z));
        int from = Compass.point(Compass.heading(a.x - b.x, a.z - b.z));
        return lang.get(a.y - b.y >= 3 ? "site.hall.down" : "site.hall.level",
            "from", lang.get("dir." + Compass.POINTS[from]), "to", lang.get("dir." + Compass.POINTS[to]));
    }

    /** "in the chamber with a pool of water": for the finders' Where column (V1.1 §5). */
    public String where(Node n, SiteContext ctx) {
        List<Fact> facts = facts(n, ctx);
        return lang.get("site.where", "noun", nounPhrase(n, false), "with", with(facts.subList(0, Math.min(1, facts.size()))));
    }

    /** "a large, low chamber" (article) or "large, low chamber" (none). */
    public String nounPhrase(Node n, boolean article) {
        List<String> adj = new ArrayList<>();
        String size = size(n);
        if (size != null) adj.add(lang.get("site.size." + size));
        String shape = shape(n);
        if (shape != null) adj.add(lang.get("site.shape." + shape));
        String body = adj.isEmpty() ? noun(n) : join(adj) + " " + noun(n);
        return article ? article(body) : body;
    }

    private String noun(Node n) {
        if (n.type == NodeType.JUNCTION) {
            int exits = n.exits.size();
            return lang.get(exits == 3 ? "site.noun.fork" : exits >= 4 ? "site.noun.crossing" : "site.noun.junction");
        }
        return lang.get("site.noun." + n.type.id());
    }

    /** small / large / huge, or null for an ordinary size. */
    String size(Node n) {
        if (n.type == NodeType.CHAMBER || n.type == NodeType.RAVINE) {
            if (n.radius < cfg.chamberSmall) return "small";
            if (n.radius < cfg.chamberLarge) return null;
            if (n.radius < cfg.chamberHuge) return "large";
            return "huge";
        }
        if (n.type == NodeType.ROOM) {
            if (n.floorArea < cfg.roomSmall) return "small";
            if (n.floorArea < cfg.roomLarge) return null;
            if (n.floorArea < cfg.roomHuge) return "large";
            return "huge";
        }
        return null;
    }

    /** long (halls), low, tall, or null. */
    String shape(Node n) {
        if (n.type != NodeType.CHAMBER && n.type != NodeType.ROOM && n.type != NodeType.RAVINE) return null;
        if (n.hall) return "long";
        int height = n.ceilingMax > 0 ? n.ceilingMax : n.bounds.sizeY();
        int width = Math.max(n.bounds.sizeX(), n.bounds.sizeZ());
        if (height <= 0 || width <= 0) return null;
        if (height * cfg.lowRatio <= width) return "low";
        if (height >= width && height >= cfg.tallMin) return "tall";
        return null;
    }

    private String with(List<Fact> facts) {
        if (facts.isEmpty()) return "";
        String list = facts.size() == 1 ? phrase(facts.get(0))
            : lang.get("site.and2", "a", phrase(facts.get(0)), "b", phrase(facts.get(1)));
        return lang.get("site.with", "facts", list);
    }

    /** The facts a description names: the best {@code maxFacts}. */
    public List<Fact> top(Node n, SiteContext ctx) {
        List<Fact> out = new ArrayList<>();
        java.util.Set<String> said = new java.util.HashSet<>();
        for (Fact f : facts(n, ctx)) {
            if (out.size() >= cfg.maxFacts) break;
            // Never the same thing twice: "stone stalactite - large and stone stalactite - small" is stone stalactites.
            if (f.kind == Fact.Kind.POOL || f.kind == Fact.Kind.SPAWNER || said.add(blockName(f.key))) out.add(f);
        }
        return out;
    }

    /** One fact as words. */
    public String phrase(Fact f) {
        switch (f.kind) {
            case BLOCK:
                if (f.wall == null) return lang.get("site.fact.block", "block", blockName(f.key));
                if (f.wall.equals("floor")) return lang.get("site.fact.blockFloor", "block", blockName(f.key));
                if (f.wall.equals("ceiling")) return lang.get("site.fact.blockCeiling", "block", blockName(f.key));
                return lang.get("site.fact.blockWall", "block", blockName(f.key), "wall", lang.get("dir." + f.wall));
            case POOL:
                return lang.get("site.fact.pool", "fluid", fluidName(f.key));
            case FURNISHING:
                if (f.count == 1) return article(blockName(f.key));
                return lang.get("site.fact.furnishingMany", "n", number(f.count), "block", blockName(f.key));
            case LANDMARK:
                return article(blockName(f.key));
            case SPAWNER:
                return lang.get("site.fact.spawner", "mob", humanize(f.key));
            default:
                return "";
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Edges
    // ---------------------------------------------------------------------------------------------------

    public Description describe(Edge e, Network net, String style) {
        return describe(e, net, null, style);
    }

    /**
     * An edge, with its most distinctive wall block when the context has a region histogram: "lined with moss"
     * (V1.1 §4.2), from the edge's boundary histogram. The same distinctiveness test as a node's block facts:
     * share here / share in the region at least {@code distinctRatio}, and at least {@code distinctMinCells}.
     */
    public Description describe(Edge e, Network net, SiteContext ctx, String style) {
        List<Fact> chosen = new ArrayList<>();
        chosen.add(new Fact(Fact.Kind.SHAPE, e.kind.id(), 1, 0, null));
        List<String> adj = new ArrayList<>();
        if ((e.kind == EdgeKind.TUNNEL || e.kind == EdgeKind.CRAWL || e.kind == EdgeKind.CORRIDOR) && e.widthMean > 0 && e.widthMean < 2) {
            adj.add(lang.get("site.shape.narrow"));
        }
        String np = edgeNoun(e, adj);
        if (TERSE.equals(style) || e.kind == EdgeKind.DOOR || e.kind == EdgeKind.OPENING) {
            return new Description(sentence(np), chosen);
        }
        String lined = "";
        String linedKey = linedKey(e, ctx);
        if (linedKey != null) {
            lined = ", " + lang.get("site.edge.lined", "block", blockName(linedKey));
            chosen.add(new Fact(Fact.Kind.BLOCK, linedKey, e.boundary.get(linedKey), 0, null));
        }
        return new Description(sentence(np + ", " + motion(e, net) + lined), chosen);
    }

    private String edgeNoun(Edge e, List<String> adj) {
        String noun = lang.get("site.edge." + e.kind.id());
        return article(adj.isEmpty() ? noun : join(adj) + " " + noun);
    }

    /** A passage's shape and where it goes, for the start of a sentence that says more. */
    public String lead(Edge e, Network net) {
        List<String> adj = new ArrayList<>();
        if ((e.kind == EdgeKind.TUNNEL || e.kind == EdgeKind.CRAWL || e.kind == EdgeKind.CORRIDOR) && e.widthMean > 0 && e.widthMean < 2) {
            adj.add(lang.get("site.shape.narrow"));
        }
        return edgeNoun(e, adj) + ", " + motion(e, net);
    }

    private String motion(Edge e, Network net) {
        List<Pos> pts = PathFinder.leg(net, e, true);
        Pos a = pts.get(0), b = pts.get(pts.size() - 1);
        int dy = b.y - a.y;
        boolean winding = GnaExport.turning(pts) > Math.PI / 2;
        String vertical = dy <= -3 ? "Down" : dy >= 3 ? "Up" : "Level";
        String motion = lang.get("site.edge.motion." + (winding ? "winding" : "leading") + vertical);
        if (a.x == b.x && a.z == b.z) return motion;
        String dir = lang.get("dir." + Compass.POINTS[Compass.point(Compass.heading(b.x - a.x, b.z - a.z))]);
        return lang.get("site.edge.toward", "motion", motion, "dir", dir);
    }

    /** The boundary key most over-represented against the region, or null (no region, or nothing distinctive). */
    private String linedKey(Edge e, SiteContext ctx) {
        if (ctx == null || e.boundary.isEmpty()) return null;
        long regionTotal = ctx.regionTotal();
        if (regionTotal <= 0) return null;
        long here = 0;
        for (int v : e.boundary.values()) here += v;
        String best = null;
        double bestRatio = 0;
        for (java.util.Map.Entry<String, Integer> x : e.boundary.entrySet()) {
            if (x.getValue() < cfg.distinctMinCells) continue;
            Integer r = ctx.region.get(x.getKey());
            double shareRegion = r == null || r == 0 ? 1.0 / regionTotal : (double) r / regionTotal;
            double ratio = ((double) x.getValue() / here) / shareRegion;
            if (ratio >= cfg.distinctRatio && ratio > bestRatio) {
                best = x.getKey();
                bestRatio = ratio;
            }
        }
        return best;
    }

    // ---------------------------------------------------------------------------------------------------
    // Words
    // ---------------------------------------------------------------------------------------------------

    /** The block's name for a sentence ("copper ore", {@link halsmapper.core.find.Names#spoken}). */
    public String blockName(String key) {
        return halsmapper.core.find.Names.spoken(blocks, key);
    }

    public String fluidName(String key) {
        String k = "site.fluid." + key;
        return lang.has(k) ? lang.get(k) : humanize(key);
    }

    /** "Ore_Copper_Stone" to "ore copper stone". */
    public static String humanize(String key) {
        int slash = key.lastIndexOf('/');
        String k = slash >= 0 ? key.substring(slash + 1) : key;
        return k.replace('_', ' ').toLowerCase(Locale.ROOT);
    }

    String number(int n) {
        String k = "site.num." + n;
        return lang.has(k) ? lang.get(k) : String.valueOf(n);
    }

    String article(String body) {
        if (body.isEmpty()) return body;
        char c = Character.toLowerCase(body.charAt(0));
        boolean vowel = c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u';
        return lang.get(vowel ? "site.an" : "site.a", "x", body);
    }

    String sentence(String s) {
        return lang.get("site.sentence", "x", Lang.capitalize(s));
    }

    private static String join(List<String> adj) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < adj.size(); i++) {
            if (i > 0) b.append(", ");
            b.append(adj.get(i));
        }
        return b.toString();
    }
}
