package halsmapper.core.describe;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.network.Edge;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.space.FloodFill;
import halsmapper.core.space.Heights;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * What a player sees from where they stand, in words (V1.1 §4.3): the floor and walls with any ore showing, up to three
 * things that catch the eye, and the prefab they're in or near with what's in it. The shape is given, from the survey or
 * the open space. Everything comes from the live blocks around the viewer, in the space {@link FloodFill} reaches, and
 * counts only with a clear line of sight ({@link Sight}).
 *
 * <p>In grains ({@link #step}): the fill, the cells sorted into surfaces and things, the neighbours, then the looking, at
 * most 200 lines in all. Deterministic.
 */
public final class Scene {
    /** Lines of sight tried: for surfaces, for ores, for things. */
    static final int FLOOR_RAYS = 40, WALL_RAYS = 60, ORE_RAYS = 30, THING_RAYS = 200;
    /** A kind stops being looked for after this many lines of sight in a row see none of it (V1.1 §4.3.9 item 1). */
    static final int MISSES = 30;
    /** A surface is named by a material with this share of it (percent); or by two, when the second has SHARE_TWO. */
    static final int SHARE_ONE = 40, SHARE_TWO = 25;
    /**
     * What the place is made of is told from the faces within this many blocks of the eye; with fewer than MADE_ENOUGH of
     * them seen, from every face that close, seen or not (V1.1 §4.3.9 item 8).
     */
    static final int MADE_NEAR = 8, MADE_ENOUGH = 40;
    /** Moss or ivy on this share of the walls makes them mossy. */
    static final int MOSSY = 25;
    /** This many of a thing is "a patch" or "many"; fewer are counted. */
    static final int MANY = 10;
    /** A prefab with a visible block this near is said. */
    static final int PREFAB_NEAR = 16;
    /**
     * A prefab known only by its blocks is said from this match (percent). In a real world the matcher reports plenty of
     * sewers and stone circles at 5 to 43 percent that aren't there (2026-12-04), so a low match never means "ruined" for it.
     */
    static final int MATCH = 60;
    private static final int SIGNATURE = 3;
    /** How far from a neighbour's middle its things are looked for. */
    static final int NEIGHBOUR_REACH = 12;

    private static final int[][] SIDES = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}};
    private static final int[][] AROUND = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};

    /** One kind of thing: the cells it's in, and the ones seen. */
    private static final class Thing {
        final String name;
        final Eyecatch.Entry entry;
        final String key;
        final BlockClass cls;
        final List<Pos> cells = new ArrayList<>();
        final List<Pos> seen = new ArrayList<>();
        /** The state each cell's key names (P16), where it names one. */
        final Map<Pos, String> stateOf = new HashMap<>();
        /** Some cell isn't in the "Off" state: an unlit torch doesn't glow. */
        boolean lit;
        boolean shared;

        Thing(String name, Eyecatch.Entry entry, String key, BlockClass cls) {
            this.name = name;
            this.entry = entry;
            this.key = key;
            this.cls = cls;
        }

        int weight() {
            return entry == null ? Eyecatch.CLUTTER_WEIGHT : entry.weight;
        }
    }

    private final Heights heights;
    private final WorldView v;
    private final BlockTable blocks;
    private final Pos feet;
    private final Pos eye;
    private final boolean sky;
    private final Lang lang;
    private final DescriberData data;
    private final SiteDescriber words;

    private final List<PrefabHit> prefabs = new ArrayList<>();
    private Network net;
    private Node node;
    private Life life;
    private String world;
    private String player;
    private String[] landmark;
    /** Signs of life said: the creature roles a player was told of. */
    public final List<String> signs = new ArrayList<>();
    /** Something lives here that the player doesn't know. */
    public boolean unknownLife;

    private int stage;
    private FloodFill.Result fill;
    private final List<Pos[]> floor = new ArrayList<>();
    private final List<Pos[]> walls = new ArrayList<>();
    private final List<Pos> ores = new ArrayList<>();
    private final TreeMap<String, Thing> things = new TreeMap<>();
    private final TreeMap<String, List<Pos>> pools = new TreeMap<>();
    private List<Node> near = new ArrayList<>();
    private final Set<String> sharedNames = new HashSet<>();

    private String surfaces;
    /** What the area around is made of, asked for only when nothing close is (the inventory, or the surveyed walls). */
    private java.util.function.Supplier<Map<String, Integer>> region;
    /** For replays: where the materials came from (seen, near or region), and what the surfaces pass cost. */
    private String madeFrom = "";
    private double madeMs;
    private final TreeMap<String, Integer> oresSeen = new TreeMap<>();
    private final List<Fact> surfaceFacts = new ArrayList<>();
    private final Set<String> surfaceNames = new HashSet<>();
    private final List<Pos> seenCells = new ArrayList<>();
    private final List<Thing> seenThings = new ArrayList<>();

    /** {@code at}: the viewer's feet; when that cell isn't open (a slab), the one above is used. */
    public Scene(Heights heights, Pos at, Lang lang, DescriberData data) {
        this.heights = heights;
        this.v = heights.view();
        this.blocks = v.blocks();
        this.feet = v.isOpen(at.x, at.y, at.z) ? at : at.offset(0, 1, 0);
        this.eye = v.isOpen(feet.x, feet.y + 1, feet.z) ? feet.offset(0, 1, 0) : feet;
        this.sky = heights.outside(feet.x, feet.y, feet.z);
        this.lang = lang;
        this.data = data;
        this.words = new SiteDescriber(lang, blocks, data);
    }

    /** The prefabs around the viewer; the ones with no name in the language files are never said. */
    public Scene prefabs(List<PrefabHit> hits) {
        prefabs.addAll(hits);
        return this;
    }

    /** The surveyed place the viewer is in: what its neighbours have too is said last (V1.1 §4.1). */
    public Scene in(Network network, Node n) {
        net = network;
        node = n;
        return this;
    }

    /** Who is looking, and where: for signs of life (V1.1 §4.3.7) and the landmark's name. Any of them may be null. */
    public Scene viewer(String world, String player, Life life, Places places) {
        this.world = world;
        this.player = player;
        this.life = life;
        this.landmark = places == null || world == null ? null : places.at(world, feet, player);
        return this;
    }

    /** What the area around is made of, by block key: the last resort when no face is close (V1.1 §4.3.9 item 8). */
    public Scene region(java.util.function.Supplier<Map<String, Integer>> around) {
        region = around;
        return this;
    }

    /** The landmark the description named, or null. */
    public String landmark() {
        return landmark == null ? null : landmark[0];
    }

    /** One grain; true when it's ready. */
    public boolean step() {
        switch (stage) {
            case 0: {
                FloodFill.Options o = new FloodFill.Options().standingAt(heights, feet);
                // Under cover the look stops at the open sky, as a cave mouth's description should.
                if (!sky) o.filter((x, y, z) -> !heights.outside(x, y, z));
                fill = FloodFill.fill(heights, feet, o);
                stage = fill.size() == 0 ? 5 : 1;
                return stage == 5;
            }
            case 1:
                sort();
                stage = 2;
                return false;
            case 2:
                look();
                near = neighbours();
                stage = 3;
                return false;
            case 3:
                if (!near.isEmpty()) {
                    shared(near.remove(near.size() - 1));
                    return false;
                }
                for (Thing t : things.values()) t.shared = sharedNames.contains(t.name);
                stage = 4;
                return false;
            case 4:
                seeThings();
                stage = 5;
                return true;
            default:
                return true;
        }
    }

    /** For test replays: each thing in the order it's looked at, with its cells and the ones seen; then the ores seen. */
    public String trace() {
        List<Thing> l = new ArrayList<>(things.values());
        l.sort((a, b) -> order(a, a.cells.size(), b, b.cells.size()));
        StringBuilder b = new StringBuilder("fill ").append(fill == null ? 0 : fill.size()).append(", eye ").append(eye).append(':');
        for (Thing t : l) b.append(' ').append(t.name).append(' ').append(t.seen.size()).append('/').append(t.cells.size()).append(',');
        b.append(" ores ").append(oresSeen).append(" of ").append(ores.size());
        return b.append("; made of: ").append(madeFrom).append(String.format(Locale.ROOT, ", %.1f ms", madeMs)).toString();
    }

    /** True when there's no open space at the viewer: nothing to say. */
    public boolean empty() {
        return fill == null || fill.size() == 0;
    }

    // ---------------------------------------------------------------------------------------------------
    // Collecting
    // ---------------------------------------------------------------------------------------------------

    private void sort() {
        Set<Pos> solids = new HashSet<>();
        for (Pos c : fill.cells) {
            BlockInfo here = v.info(c.x, c.y, c.z);
            if (here != null && !here.isAir()) thing(here, c);
            int f = v.fluid(c.x, c.y, c.z);
            if (f != 0) pools.computeIfAbsent(v.source().fluids().key(f), k -> new ArrayList<>()).add(c);
            solid(c, c.offset(0, -1, 0), v.isOpen(c.x, c.y + 1, c.z) ? floor : null, solids);
            solid(c, c.offset(0, 1, 0), null, solids);
            for (int[] d : SIDES) solid(c, c.offset(d[0], d[1], d[2]), walls, solids);
        }
    }

    /** A cell beside the open space: a face of the floor or a wall, an ore, or a thing too solid to walk through. */
    private void solid(Pos open, Pos p, List<Pos[]> faces, Set<Pos> seen) {
        BlockInfo b = v.info(p.x, p.y, p.z);
        if (b == null || !b.blocksMovement) return;
        boolean object = data.eyecatch.of(b) != null || loose(b);
        if (seen.add(p)) {
            if (object) thing(b, p);
            else if (ore(b)) ores.add(p);
        }
        if (faces != null && !object) faces.add(new Pos[] {open, p});
    }

    /** By its name: the game classes crystals with the ores. Cracked ore counts too, said as streaks. */
    private boolean ore(BlockInfo b) {
        return b.cls == BlockClass.ORE && (cracked(b.key) != null || words.blockName(b.key).endsWith(" ore"));
    }

    /**
     * {@code [metal, rock]} for cracked ore ({@code Ore_Iron_Basalt_Cracked}, the game's "Cracked Basalt"), else null. It
     * shows its metal but gives none, and {@code /hm find} doesn't list it, so it's "streaks of iron", never "iron ore"
     * (V1.1 §4.3.9 item 6).
     */
    static String[] cracked(String key) {
        if (!key.startsWith("Ore_") || !key.endsWith("_Cracked")) return null;
        int a = key.indexOf('_', 4);
        if (a < 0) return null;
        int end = key.length() - "_Cracked".length();
        String rock = a + 1 < end ? key.substring(a + 1, end).replace('_', ' ').toLowerCase(Locale.ROOT) : "rock";
        return new String[] {key.substring(4, a).toLowerCase(Locale.ROOT), rock};
    }

    private static boolean loose(BlockInfo b) {
        return b.cls == BlockClass.CLUTTER || b.cls == BlockClass.CONTAINER || b.cls == BlockClass.LIGHT || b.cls == BlockClass.FIRE;
    }

    private void thing(BlockInfo b, Pos p) {
        Eyecatch.Entry e = data.eyecatch.of(b);
        if (e == null ? !loose(b) : e.weight == 0) return;
        String name = nameOf(b, e);
        Thing t = things.get(name);
        if (t == null) things.put(name, t = new Thing(name, e, b.key, b.cls));
        t.cells.add(p);
        String state = Eyecatch.state(b.key);
        if (state != null) t.stateOf.put(p, state);
        if (!Eyecatch.OFF.equals(state)) t.lit = true;
    }

    private String nameOf(BlockInfo b, Eyecatch.Entry e) {
        return e != null && e.name != null ? e.name : words.blockName(b.key);
    }

    private int nearer(Pos a, Pos b) {
        int c = Long.compare(a.dist2(eye), b.dist2(eye));
        return c != 0 ? c : a.compareTo(b);
    }

    // ---------------------------------------------------------------------------------------------------
    // Surfaces
    // ---------------------------------------------------------------------------------------------------

    private void look() {
        long t0 = System.nanoTime();
        TreeMap<String, Integer> floorMade = new TreeMap<>(), wallMade = new TreeMap<>();
        // What the place is made of is what's close: the faces seen within MADE_NEAR of the eye (V1.1 §4.3.9 item 8).
        List<Pos[]> floorSeen = faces(close(floor, true), FLOOR_RAYS, floorMade);
        List<Pos[]> wallsSeen = faces(close(walls, true), WALL_RAYS, wallMade);
        madeFrom = "seen " + (floorSeen.size() + wallsSeen.size());
        if (floorSeen.size() + wallsSeen.size() < MADE_ENOUGH) {
            // Too few seen, as in an open field: every exposed face that close, seen or not.
            floorMade.clear();
            wallMade.clear();
            List<Pos[]> f = close(floor, false), w = close(walls, false);
            count(f, floorMade);
            count(w, wallMade);
            if (!floorMade.isEmpty() || !wallMade.isEmpty()) {
                wallsSeen = w;
                madeFrom = "near " + (f.size() + w.size());
            }
        }
        if (floorMade.isEmpty() && wallMade.isEmpty() && region != null) {
            // Last of all, what the area around is made of: the inventory, or the surveyed walls.
            Map<String, Integer> r = region.get();
            if (r != null) {
                for (Map.Entry<String, Integer> e : r.entrySet()) {
                    BlockInfo b = blocks.byKey(e.getKey());
                    if (b == null || !b.blocksMovement || ore(b) || data.eyecatch.of(b) != null || loose(b)) continue;
                    String name = data.materials.name(blocks, b.key);
                    if (name.isEmpty()) continue;
                    (sky ? floorMade : wallMade).merge(name, e.getValue(), Integer::sum);
                    surfaceKeys.putIfAbsent(name, b.key);
                }
                madeFrom = "region";
            }
        }
        madeMs = (System.nanoTime() - t0) / 1_000_000.0;
        int moss = 0;
        for (Pos[] f : wallsSeen) {
            Eyecatch.Entry e = data.eyecatch.of(v.info(f[0].x, f[0].y, f[0].z));
            if (e != null && e.moss) moss++;
        }
        boolean mossy = !wallsSeen.isEmpty() && moss * 100 >= wallsSeen.size() * MOSSY;
        if (sky) {
            surfaces = underfoot(floorMade);
            return;
        }
        String fl = surface(floorMade, "floor", false);
        String wa = surface(wallMade, "walls", mossy);
        String one = only(floorMade);
        if (fl != null && wa != null && !mossy && one != null && one.equals(only(wallMade))) {
            surfaces = lang.get("site.surface.same", "material", one);
        } else if (fl != null && wa != null) {
            surfaces = lang.get(one == null ? "site.surface.bothLong" : "site.surface.both", "floor", fl, "walls", wa);
        } else {
            surfaces = fl != null ? fl : wa;
        }
        Collections.sort(ores, this::nearer);
        for (int i = 0; i < Math.min(ORE_RAYS, ores.size()); i++) {
            Pos p = ores.get(i);
            if (!Sight.clear(v, eye, p)) continue;
            oresSeen.merge(v.info(p.x, p.y, p.z).key, 1, Integer::sum);
            seenCells.add(p);
        }
    }

    /** The faces within MADE_NEAR of the eye; with {@code facing}, only those on the side that faces the viewer. */
    private List<Pos[]> close(List<Pos[]> all, boolean facing) {
        List<Pos[]> in = new ArrayList<>();
        for (Pos[] f : all) {
            if (f[0].dist2(eye) > (long) MADE_NEAR * MADE_NEAR) continue;
            int side = (f[0].x - f[1].x) * (eye.x - f[0].x) + (f[0].y - f[1].y) * (eye.y - f[0].y) + (f[0].z - f[1].z) * (eye.z - f[0].z);
            if (!facing || side >= 0) in.add(f);
        }
        return in;
    }

    /** What these faces are made of, by name, without looking. */
    private void count(List<Pos[]> faces, Map<String, Integer> made) {
        for (Pos[] f : faces) {
            BlockInfo b = v.info(f[1].x, f[1].y, f[1].z);
            if (b == null || ore(b)) continue;
            String name = data.materials.name(blocks, b.key);
            if (name.isEmpty()) continue;
            made.merge(name, 1, Integer::sum);
            surfaceKeys.putIfAbsent(name, b.key);
        }
    }

    /** The faces seen, of an even sample; what they're made of is counted into {@code made}, by name. */
    private List<Pos[]> faces(List<Pos[]> in, int rays, Map<String, Integer> made) {
        List<Pos[]> out = new ArrayList<>();
        int n = Math.min(rays, in.size());
        for (int i = 0; i < n; i++) {
            Pos[] f = in.get((int) ((long) i * in.size() / n));
            if (!Sight.clear(v, eye, f[0])) continue;
            BlockInfo b = v.info(f[1].x, f[1].y, f[1].z);
            if (ore(b)) continue;
            String name = data.materials.name(blocks, b.key);
            if (name.isEmpty()) continue;
            out.add(f);
            seenCells.add(f[1]);
            made.merge(name, 1, Integer::sum);
            surfaceKeys.putIfAbsent(name, b.key);
        }
        return out;
    }

    /** A material's name to one of its block keys, for the facts. */
    private final Map<String, String> surfaceKeys = new HashMap<>();

    private static List<Map.Entry<String, Integer>> biggest(Map<String, Integer> made) {
        List<Map.Entry<String, Integer>> l = new ArrayList<>(made.entrySet());
        l.sort((a, b) -> {
            int c = Integer.compare(b.getValue(), a.getValue());
            return c != 0 ? c : a.getKey().compareTo(b.getKey());
        });
        return l;
    }

    private static int total(Map<String, Integer> made) {
        int n = 0;
        for (int i : made.values()) n += i;
        return n;
    }

    /** The one material a surface is named by, or null. */
    private static String only(Map<String, Integer> made) {
        if (made.isEmpty()) return null;
        Map.Entry<String, Integer> top = biggest(made).get(0);
        return top.getValue() * 100 >= total(made) * SHARE_ONE ? top.getKey() : null;
    }

    /** "a dirt floor", "walls of stone and dirt", "rough walls"; null when nothing of it is seen. */
    private String surface(Map<String, Integer> made, String which, boolean mossy) {
        if (made.isEmpty()) return null;
        List<Map.Entry<String, Integer>> l = biggest(made);
        String one = only(made);
        if (one != null) {
            surfaceFact(l.get(0), which);
            // "mossy stone" is said once: its blocks may be the mossy kind already.
            String m = mossy && !one.startsWith("moss") ? lang.get("site.surface.mossy", "material", one) : one;
            String s = lang.get("site.surface." + which, "material", m);
            return which.equals("floor") ? words.article(s) : s;
        }
        if (l.size() > 1 && l.get(1).getValue() * 100 >= total(made) * SHARE_TWO) {
            surfaceFact(l.get(0), which);
            surfaceFact(l.get(1), which);
            return lang.get("site.surface." + which + (mossy ? "Mossy2" : "2"), "a", l.get(0).getKey(), "b", l.get(1).getKey());
        }
        return lang.get("site.surface." + which + (mossy ? "RoughMossy" : "Rough"));
    }

    /** In the open there are no walls, and the floor is what's underfoot: "grass", "sand and gravel"; null for a mix. */
    private String underfoot(Map<String, Integer> made) {
        if (made.isEmpty()) return null;
        List<Map.Entry<String, Integer>> l = biggest(made);
        String one = only(made);
        if (one == null && (l.size() < 2 || l.get(1).getValue() * 100 < total(made) * SHARE_TWO)) return null;
        surfaceFact(l.get(0), "floor");
        if (one != null) return lang.get("site.surface.underfoot", "material", one);
        surfaceFact(l.get(1), "floor");
        return lang.get("site.surface.underfoot2", "a", l.get(0).getKey(), "b", l.get(1).getKey());
    }

    private void surfaceFact(Map.Entry<String, Integer> m, String which) {
        surfaceNames.add(m.getKey());
        surfaceFacts.add(new Fact(Fact.Kind.BLOCK, surfaceKeys.get(m.getKey()), m.getValue(), 0, which));
    }

    // ---------------------------------------------------------------------------------------------------
    // The neighbour rule
    // ---------------------------------------------------------------------------------------------------

    private List<Node> neighbours() {
        List<Node> out = new ArrayList<>();
        if (net == null || node == null || data.config.neighbourRule == 0) return out;
        for (Edge e : net.edgesAt(node.id)) {
            Node o = net.node(e.other(node.id));
            if (o != null && o != node && !o.bounds.isEmpty() && !out.contains(o)) out.add(o);
        }
        return out;
    }

    /** The name of the thing a block is, when that's one of those here; null otherwise. Looked up once a block type. */
    private String thingAt(int id) {
        if (id == WorldView.UNKNOWN) return null;
        if (names.containsKey(id)) return names.get(id);
        BlockInfo b = blocks.get(id);
        Eyecatch.Entry e = data.eyecatch.of(b);
        String n = b.isAir() || (e == null && !loose(b)) ? null : nameOf(b, e);
        if (n != null && !things.containsKey(n)) n = null;
        names.put(id, n);
        return n;
    }

    private final Map<Integer, String> names = new HashMap<>();

    /** Which of the things here a neighbouring place holds too. Cells of this place don't count. */
    private void shared(Node o) {
        Box b = o.bounds, here = node.bounds;
        int r = NEIGHBOUR_REACH;
        for (int y = Math.max(b.minY - 1, o.pos.y - r); y <= Math.min(b.maxY + 1, o.pos.y + r); y++) {
            for (int z = Math.max(b.minZ - 1, o.pos.z - r); z <= Math.min(b.maxZ + 1, o.pos.z + r); z++) {
                for (int x = Math.max(b.minX - 1, o.pos.x - r); x <= Math.min(b.maxX + 1, o.pos.x + r); x++) {
                    String name = thingAt(v.block(x, y, z));
                    if (name == null) continue;
                    if (!here.isEmpty() && x >= here.minX - 1 && x <= here.maxX + 1 && y >= here.minY - 1 && y <= here.maxY + 1
                        && z >= here.minZ - 1 && z <= here.maxZ + 1) continue;
                    sharedNames.add(name);
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Things
    // ---------------------------------------------------------------------------------------------------

    /** How many of a kind are in the viewer's space (the fill): its amount, said only if one was seen (§4.3.9 item 3). */
    private static int amount(Thing t) {
        return t.cells.size();
    }

    /** Counted one by one, as "five torches": things that are one each (coffins, statues) and lights (§4.3.9 item 3). */
    private static boolean counted(Thing t) {
        return (t.entry != null && t.entry.one) || t.cls == BlockClass.LIGHT || t.cls == BlockClass.FIRE;
    }

    /** At its "many" count: "thick with cobwebs". */
    private static boolean many(Thing t) {
        return !counted(t) && amount(t) >= (t.entry == null ? Eyecatch.MANY_AT : t.entry.manyAt);
    }

    /** A kind at its many count ranks as decoration, weight at least 4 (§4.3.9 item 3). */
    private static int weight(Thing t) {
        return many(t) ? Math.max(t.weight(), 4) : t.weight();
    }

    private double score(Thing t, int count) {
        double s = weight(t) * SiteDescriber.counted(count);
        boolean glows = t.lit && ((t.entry != null && t.entry.glows) || t.cls == BlockClass.LIGHT || t.cls == BlockClass.FIRE);
        if (glows && !sky) s *= data.config.glowMultiplier;
        return near(t) ? s * data.config.nearMultiplier : s;
    }

    /** A seen block within reach of the hand (§4.3.9 item 5). */
    private boolean near(Thing t) {
        long r = data.config.nearBlocks;
        for (Pos p : t.seen) if (p.dist2(eye) <= r * r) return true;
        return false;
    }

    private int tier(Thing t) {
        int tier = data.config.tier(weight(t) > Eyecatch.CLUTTER_WEIGHT ? "eyecatch" : "furnishing");
        // The neighbour rule demotes only what's thin here (§4.3.9 item 2): moss all over a mossy cave is still said.
        return t.shared && t.seen.size() < MANY ? tier + SiteDescriber.SHARED : tier;
    }

    private void seeThings() {
        List<Thing> l = new ArrayList<>(things.values());
        for (Thing t : l) {
            t.cells.sort(this::nearer);
            if (t.entry != null && t.entry.one) whole(t);
        }
        // Looked at in rank order, before the neighbour rule (it needs what's seen).
        l.sort((a, b) -> {
            int c = Integer.compare(data.config.tier(weight(a) > Eyecatch.CLUTTER_WEIGHT ? "eyecatch" : "furnishing"),
                data.config.tier(weight(b) > Eyecatch.CLUTTER_WEIGHT ? "eyecatch" : "furnishing"));
            if (c == 0) c = Double.compare(score(b, b.cells.size()), score(a, a.cells.size()));
            return c != 0 ? c : a.name.compareTo(b.name);
        });
        // Each kind gets its own lines of sight, nearest first, until it has seen 10 or missed 30 in a row: one kind hidden
        // behind the walls mustn't use up the looking for the rest (hm-1-0-2 s2.1; §4.3.9 item 1).
        int rays = 0;
        for (Thing t : l) {
            int missed = 0;
            for (Pos p : t.cells) {
                if (rays >= THING_RAYS || missed >= MISSES || t.seen.size() >= MANY) break;
                rays++;
                if (!Sight.clear(v, eye, p)) {
                    missed++;
                    continue;
                }
                missed = 0;
                t.seen.add(p);
                seenCells.add(p);
            }
            if (!t.seen.isEmpty()) seenThings.add(t);
        }
        seenThings.sort((a, b) -> order(a, a.seen.size(), b, b.seen.size()));
    }

    private int order(Thing a, int na, Thing b, int nb) {
        int c = Integer.compare(tier(a), tier(b));
        if (c == 0) c = Double.compare(score(b, nb), score(a, na));
        return c != 0 ? c : a.name.compareTo(b.name);
    }

    /** A coffin fills several cells: of cells side by side with the same block, one is kept (the nearest). */
    private void whole(Thing t) {
        Set<Pos> left = new HashSet<>(t.cells);
        List<Pos> sorted = new ArrayList<>(t.cells);
        t.cells.clear();
        for (Pos p : sorted) {
            if (!left.remove(p)) continue;
            t.cells.add(p);
            List<Pos> todo = new ArrayList<>();
            todo.add(p);
            while (!todo.isEmpty()) {
                Pos q = todo.remove(todo.size() - 1);
                int id = v.block(q.x, q.y, q.z);
                for (int[] d : AROUND) {
                    Pos n = q.offset(d[0], d[1], d[2]);
                    if (v.block(n.x, n.y, n.z) == id && left.remove(n)) todo.add(n);
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Words
    // ---------------------------------------------------------------------------------------------------

    /**
     * The description, once {@link #step} is done. {@code lead}: the shape's words, with its article ("a long chamber
     * running north to south"); {@code longLead}: they say a way it goes, so a comma follows. {@code shape}: the shape's fact. {@code distinct}: the place's other facts
     * ({@link SiteDescriber#facts}), of which landmarks and the wall blocks that stand out are used, when seen.
     */
    public Description describe(String lead, boolean longLead, Fact shape, List<Fact> distinct) {
        List<Fact> facts = new ArrayList<>();
        facts.add(shape);
        StringBuilder first = new StringBuilder(lead);
        String ore = ore(facts);
        if (surfaces != null) {
            // "a large, low chamber with", but "a tunnel, leading north, with".
            first.append(lang.get(sky ? "site.scene.open" : longLead ? "site.scene.withComma" : "site.scene.with", "surfaces", surfaces));
            facts.addAll(surfaceFacts);
        }
        if (ore != null) first.append(lang.get("site.scene.ore", "ore", ore));
        StringBuilder out = new StringBuilder(words.sentence(first.toString()));

        PrefabHit prefab = prefab();
        Set<Thing> placed = new HashSet<>();
        if (prefab != null) out.append(' ').append(place(prefab, placed, facts));
        List<String> said = features(prefab != null ? data.config.maxFeaturesInPrefab : data.config.maxFeatures, placed, distinct, facts);
        if (!said.isEmpty()) out.append(' ').append(words.sentence(lang.list(said)));
        String alive = life(facts);
        if (alive != null) out.append(' ').append(alive);
        return new Description(out.toString(), facts);
    }

    /** Signs-of-life words: how far around the viewer spawners count. */
    static final int LIFE_REACH = 24;

    /**
     * Part 5 (V1.1 §4.3.7): "You see signs of spiders and goblins." for creatures the player knows; "Something lives here."
     * when there are only ones they don't. Nothing with no one asking.
     */
    private String life(List<Fact> facts) {
        if (life == null || player == null || world == null) return null;
        java.util.LinkedHashMap<String, String> known = new java.util.LinkedHashMap<>();
        for (String role : life.roles(world, feet, LIFE_REACH)) {
            if (!life.knows(player, role)) {
                unknownLife = true;
                continue;
            }
            String kind = signsKind(role);
            if (!known.containsKey(kind)) known.put(kind, role);
        }
        if (known.isEmpty()) return unknownLife ? words.sentence(lang.get("site.life.unknown")) : null;
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, String> e : known.entrySet()) {
            if (names.size() >= 2) break;
            names.add(lang.has("signs." + e.getKey()) ? lang.get("signs." + e.getKey()) : lang.plural(e.getKey().toLowerCase(Locale.ROOT)));
            signs.add(e.getValue());
            facts.add(new Fact(Fact.Kind.SPAWNER, e.getValue(), 1, 0, null, data.config.tier("spawner")));
        }
        return words.sentence(lang.get("site.life.signs", "what", lang.list(names)));
    }

    /** "Skeleton_Fighter_Patrol" to "Skeleton": creatures of a kind are said once. */
    static String signsKind(String role) {
        int u = role.indexOf('_');
        return u > 0 ? role.substring(0, u) : role;
    }

    /**
     * The ore part (§4.3.9 items 4 and 6), by visible faces: "a little copper ore showing", "copper and iron ore showing",
     * "veins of copper ore", "copper ore and streaks of iron showing", "streaks of iron in the basalt". Null for none.
     */
    private String ore(List<Fact> facts) {
        // By name: copper ore in stone and in slate is one thing.
        TreeMap<String, Integer> names = new TreeMap<>(), streaks = new TreeMap<>();
        Map<String, String> keys = new HashMap<>();
        String rock = null;
        for (Map.Entry<String, Integer> e : oresSeen.entrySet()) {
            String[] c = cracked(e.getKey());
            if (c != null) {
                streaks.merge(c[0], e.getValue(), Integer::sum);
                if (rock == null) rock = c[1];
                continue;
            }
            String n = words.blockName(e.getKey());
            names.merge(n, e.getValue(), Integer::sum);
            keys.putIfAbsent(n, e.getKey());
        }
        int little = data.config.oreLittle, veins = data.config.oreVeins;
        String real = null;
        boolean realVeins = false;
        if (!names.isEmpty()) {
            List<Map.Entry<String, Integer>> l = biggest(names);
            for (int i = 0; i < Math.min(2, l.size()); i++) facts.add(new Fact(Fact.Kind.BLOCK, keys.get(l.get(i).getKey()), l.get(i).getValue(), 0, null));
            String a = l.get(0).getKey();
            if (l.size() > 1) {
                String b = l.get(1).getKey(), ore = " ore";
                if (a.endsWith(ore) && b.endsWith(ore)) a = a.substring(0, a.length() - ore.length());
                a = lang.get("site.scene.ore2", "a", a, "b", b);
            }
            int n = l.get(0).getValue();
            realVeins = n >= veins;
            real = lang.get(n <= little ? "site.ore.little" : realVeins ? "site.ore.veins" : "site.ore.plain", "ore", a);
        }
        if (streaks.isEmpty()) return real == null ? null : realVeins ? real : lang.get("site.ore.showing", "what", real);
        Map.Entry<String, Integer> top = biggest(streaks).get(0);
        int k = top.getValue();
        String metal = top.getKey();
        if (real != null) {
            String st = lang.get(k <= little ? "site.ore.streaksFew" : "site.ore.streaks", "metal", metal);
            return lang.get("site.ore.showing", "what", lang.get("site.scene.ore2", "a", real, "b", st));
        }
        if (k >= veins) return lang.get("site.ore.streaked", "metal", metal);
        return lang.get("site.ore.streaksIn", "streaks", lang.get(k <= little ? "site.ore.streaksFew" : "site.ore.streaks", "metal", metal), "rock", rock);
    }

    private List<String> features(int max, Set<Thing> placed, List<Fact> distinct, List<Fact> facts) {
        List<Fact> ranked = new ArrayList<>();
        Map<Fact, String> say = new HashMap<>();
        for (Thing t : seenThings) {
            if (placed.contains(t)) continue;
            Fact f = new Fact(Fact.Kind.FURNISHING, t.key, t.seen.size(), score(t, t.seen.size()), null, tier(t));
            ranked.add(f);
            say.put(f, spoken(t, t.seen, true));
        }
        for (Map.Entry<String, List<Pos>> e : pools.entrySet()) {
            List<Pos> cells = e.getValue();
            if (cells.size() < data.config.poolMinCells) continue;
            cells.sort(this::nearer);
            boolean seen = false;
            for (int i = 0; i < Math.min(4, cells.size()) && !seen; i++) seen = Sight.clear(v, eye, cells.get(i));
            if (!seen) continue;
            boolean lava = e.getKey().toLowerCase(Locale.ROOT).contains("lava");
            Fact f = new Fact(Fact.Kind.POOL, e.getKey(), cells.size(), data.config.poolScore * (lava ? data.config.lavaMultiplier : 1), null,
                data.config.tier("pool"));
            ranked.add(f);
            say.put(f, words.phrase(f));
        }
        for (Fact f : distinct) {
            if (f.kind != Fact.Kind.LANDMARK && (f.kind != Fact.Kind.BLOCK || !standsOut(f.key)) || !sees(f.key)) continue;
            ranked.add(f);
            say.put(f, words.phrase(f));
        }
        Collections.sort(ranked);
        List<String> out = new ArrayList<>();
        boolean wall = false;
        for (Fact f : ranked) {
            if (out.size() >= max) break;
            if (out.contains(say.get(f))) continue;
            // One wall block that stands out is enough.
            if (f.kind == Fact.Kind.BLOCK && wall) continue;
            if (f.kind == Fact.Kind.BLOCK) wall = true;
            out.add(say.get(f));
            facts.add(f);
        }
        return out;
    }

    /** A wall block not said already, as an ore, a thing or what the walls are made of. */
    private boolean standsOut(String key) {
        BlockInfo b = blocks.byKey(key);
        if (b == null || sky || ore(b) || loose(b) || data.eyecatch.of(b) != null) return false;
        String name = data.materials.name(blocks, key);
        return !name.isEmpty() && !surfaceNames.contains(name);
    }

    private boolean sees(String key) {
        for (Pos p : seenCells) {
            BlockInfo b = v.info(p.x, p.y, p.z);
            if (b != null && b.key.equals(key)) return true;
        }
        return false;
    }

    /** "a lone torch on the wall", "three mushrooms", "a patch of mushrooms", "hanging moss". */
    private String spoken(Thing t, List<Pos> seen, boolean lone) {
        Eyecatch.Entry e = t.entry;
        String plural = e != null && e.plural != null ? e.plural : lang.plural(t.name);
        // Amounts (§4.3.9 item 3): from the viewer's space, said only once one was seen.
        if (many(t)) {
            String s = e != null && e.manyWords != null ? e.manyWords : lang.get("site.thing.everywhere", "names", e != null && e.mass ? t.name : plural);
            return e != null && e.trap ? lang.get("site.where.floor", "thing", s) : s;
        }
        if (e != null && e.mass) {
            String s = e.words != null ? e.words : t.name;
            return e.trap ? lang.get("site.where.floor", "thing", s) : s;
        }
        String s;
        if (counted(t)) {
            // Coffins, statues and lights keep their own counts, of those seen.
            int n = seen.size();
            if (n >= MANY) {
                s = lang.get(t.cls == BlockClass.PLANT || t.cls == BlockClass.CROP ? "site.thing.patch" : "site.thing.many", "names", plural);
            } else if (n > 1) {
                s = words.number(n) + " " + plural;
            } else {
                s = lone && !t.name.contains(" of ") ? lang.get("site.thing.lone", "name", t.name) : words.article(t.name);
            }
        } else {
            int n = amount(t);
            if (n <= 1) s = lone && !t.name.contains(" of ") ? lang.get("site.thing.lone", "name", t.name) : words.article(t.name);
            else if (n <= 4) s = lang.get("site.thing.few", "names", plural);
            else s = plural;
        }
        s = stated(t, seen, s);
        if (e != null && e.trap) return lang.get("site.where.floor", "thing", s);
        String where = where(seen);
        return where == null ? s : lang.get("site.where." + where, "thing", s);
    }

    /**
     * With the state the entry has a word for (§4.3.5): "an open coffin", "three coffins, all open", "three coffins, one
     * of them open". The commonest stated word is said; things in no named state aren't.
     */
    private String stated(Thing t, List<Pos> seen, String s) {
        Eyecatch.Entry e = t.entry;
        if (e == null || e.states == null || e.mass || seen.isEmpty()) return s;
        TreeMap<String, Integer> by = new TreeMap<>();
        for (Pos p : seen) {
            String state = t.stateOf.get(p);
            String w = state == null ? null : e.states.get(state);
            if (w != null) by.merge(w, 1, Integer::sum);
        }
        if (by.isEmpty()) return s;
        Map.Entry<String, Integer> top = biggest(by).get(0);
        int n = seen.size(), k = top.getValue();
        if (n == 1) return words.article(lang.get("site.thing.stateOne", "word", top.getKey(), "name", t.name));
        if (k == n) return lang.get("site.thing.stateAll", "things", s, "word", top.getKey());
        return lang.get("site.thing.stateSome", "things", s, "count", words.number(k), "word", top.getKey());
    }

    /** Where all of them are, when it's somewhere worth saying: hanging, on the wall, on a ledge. */
    private String where(List<Pos> seen) {
        String all = null;
        for (Pos p : seen) {
            String w = where(p);
            if (w == null || (all != null && !all.equals(w))) return null;
            all = w;
        }
        return all;
    }

    private String where(Pos p) {
        if (!v.isFilled(p.x, p.y - 1, p.z)) {
            if (v.isFilled(p.x, p.y + 1, p.z)) return "hanging";
            for (int[] d : SIDES) if (v.isFilled(p.x + d[0], p.y, p.z + d[2])) return "wall";
            return null;
        }
        if (p.y < feet.y + 2) return null;
        for (int[] d : SIDES) {
            int x = p.x + d[0], z = p.z + d[2];
            if (v.isOpen(x, p.y, z) && v.isOpen(x, p.y - 1, z) && v.isOpen(x, p.y - 2, z)) return "ledge";
        }
        return null;
    }

    // ---------------------------------------------------------------------------------------------------
    // Prefabs
    // ---------------------------------------------------------------------------------------------------

    /** "an old crypt", from the language files by path, the longest folder first; null when no one has named it. */
    static String prefabName(Lang lang, String prefab) {
        String p = prefab;
        while (true) {
            if (lang.has("prefab." + p)) return lang.get("prefab." + p);
            int slash = p.lastIndexOf('/');
            // One folder of the key may be any: "Cave/Nodes/*/Undead" is a crypt in every kind of rock.
            for (int a = p.indexOf('/'); a >= 0 && a < slash; a = p.indexOf('/', a + 1)) {
                String any = "prefab." + p.substring(0, a + 1) + "*" + p.substring(p.indexOf('/', a + 1));
                if (lang.has(any)) return lang.get(any);
            }
            if (slash < 0) return null;
            p = p.substring(0, slash);
        }
    }

    private static boolean inside(Box b, Pos p) {
        return p.x >= b.minX && p.x <= b.maxX && p.y >= b.minY && p.y <= b.maxY && p.z >= b.minZ && p.z <= b.maxZ;
    }

    /** The named prefab the viewer is in (the smallest), else the nearest one with a made block seen within reach. */
    private PrefabHit prefab() {
        PrefabHit in = null, by = null;
        long size = 0, d = 0;
        for (PrefabHit h : prefabs) {
            if (h.bounds.isEmpty() || (h.tier == SIGNATURE && h.match < MATCH) || prefabName(lang, h.prefab) == null) continue;
            if (inside(h.bounds, feet)) {
                long s = (long) h.bounds.sizeX() * h.bounds.sizeY() * h.bounds.sizeZ();
                if (in == null || s < size || (s == size && h.prefab.compareTo(in.prefab) < 0)) {
                    in = h;
                    size = s;
                }
                continue;
            }
            for (Pos p : seenCells) {
                long q = p.dist2(eye);
                if (q > (long) PREFAB_NEAR * PREFAB_NEAR || !inside(h.bounds, p) || (by != null && q >= d)) continue;
                // Its box takes in the ground around it: only a made thing shows it's there.
                BlockInfo b = v.info(p.x, p.y, p.z);
                if (b == null || !(b.cls == BlockClass.BUILT || b.cls == BlockClass.WOOD || loose(b))) continue;
                by = h;
                d = q;
            }
        }
        return in != null ? in : by;
    }

    private String place(PrefabHit h, Set<Thing> placed, List<Fact> facts) {
        facts.add(new Fact(Fact.Kind.PREFAB, h.prefab, 1, 0, null, data.config.tier("prefab")));
        // The landmark's name the player knows ("the East Trork camp"), else the prefab's own.
        String name = landmark != null ? lang.get("site.place.named", "name", landmark[1]) : prefabName(lang, h.prefab);
        StringBuilder b = new StringBuilder(words.sentence(lang.get(inside(h.bounds, feet) ? "site.place.in" : "site.place.near",
            "prefab", name)));
        List<String> objects = new ArrayList<>();
        for (Thing t : seenThings) {
            if (objects.size() >= 3) break;
            if (t.weight() <= Eyecatch.CLUTTER_WEIGHT || t.cls == BlockClass.PLANT || t.cls == BlockClass.CROP) continue;
            List<Pos> its = new ArrayList<>();
            for (Pos p : t.seen) if (inside(h.bounds, p)) its.add(p);
            if (its.isEmpty()) continue;
            placed.add(t);
            objects.add(spoken(t, its, false));
            facts.add(new Fact(Fact.Kind.FURNISHING, t.key, its.size(), 0, null, data.config.tier("prefab")));
        }
        if (!objects.isEmpty()) b.append(' ').append(words.sentence(lang.list(objects)));
        if (h.match < 50) b.append(' ').append(words.sentence(lang.get("site.place.ruined")));
        return b.toString();
    }
}
