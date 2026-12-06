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
    static final int FLOOR_RAYS = 40, WALL_RAYS = 60, ORE_RAYS = 30, THING_RAYS = 70;
    /** A surface is named by a material with this share of it (percent); or by two, when the second has SHARE_TWO. */
    static final int SHARE_ONE = 40, SHARE_TWO = 25;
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

    /** One grain; true when it's ready. */
    public boolean step() {
        switch (stage) {
            case 0: {
                FloodFill.Options o = new FloodFill.Options();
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

    /** By its name: the game classes crystals with the ores, and calls a worked-out iron ore "Cracked Basalt". */
    private boolean ore(BlockInfo b) {
        return b.cls == BlockClass.ORE && words.blockName(b.key).endsWith(" ore");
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
        TreeMap<String, Integer> floorMade = new TreeMap<>(), wallMade = new TreeMap<>();
        faces(floor, FLOOR_RAYS, floorMade);
        int moss = 0;
        List<Pos[]> wallsSeen = faces(walls, WALL_RAYS, wallMade);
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

    /** The faces seen, of an even sample; what they're made of is counted into {@code made}, by name. */
    private List<Pos[]> faces(List<Pos[]> all, int rays, Map<String, Integer> made) {
        List<Pos[]> in = new ArrayList<>();
        for (Pos[] f : all) {
            // Within reach, and on the side that faces the viewer.
            if (f[0].dist2(eye) > (long) Sight.REACH * Sight.REACH) continue;
            int facing = (f[0].x - f[1].x) * (eye.x - f[0].x) + (f[0].y - f[1].y) * (eye.y - f[0].y) + (f[0].z - f[1].z) * (eye.z - f[0].z);
            if (facing >= 0) in.add(f);
        }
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

    private double score(Thing t, int count) {
        double s = t.weight() * SiteDescriber.counted(count);
        boolean glows = (t.entry != null && t.entry.glows) || t.cls == BlockClass.LIGHT || t.cls == BlockClass.FIRE;
        return glows && !sky ? s * data.config.glowMultiplier : s;
    }

    private int tier(Thing t) {
        int tier = data.config.tier(t.weight() > Eyecatch.CLUTTER_WEIGHT ? "eyecatch" : "furnishing");
        return t.shared ? tier + SiteDescriber.SHARED : tier;
    }

    private void seeThings() {
        List<Thing> l = new ArrayList<>(things.values());
        for (Thing t : l) {
            t.cells.sort(this::nearer);
            if (t.entry != null && t.entry.one) whole(t);
        }
        l.sort((a, b) -> order(a, a.cells.size(), b, b.cells.size()));
        int rays = 0;
        for (Thing t : l) {
            for (Pos p : t.cells) {
                if (rays >= THING_RAYS || t.seen.size() >= MANY) break;
                rays++;
                if (!Sight.clear(v, eye, p)) continue;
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
        return new Description(out.toString(), facts);
    }

    private String ore(List<Fact> facts) {
        // By name: copper ore in stone and in slate is one thing.
        TreeMap<String, Integer> names = new TreeMap<>();
        Map<String, String> keys = new HashMap<>();
        for (Map.Entry<String, Integer> e : oresSeen.entrySet()) {
            String n = words.blockName(e.getKey());
            names.merge(n, e.getValue(), Integer::sum);
            keys.putIfAbsent(n, e.getKey());
        }
        if (names.isEmpty()) return null;
        List<Map.Entry<String, Integer>> l = biggest(names);
        for (int i = 0; i < Math.min(2, l.size()); i++) facts.add(new Fact(Fact.Kind.BLOCK, keys.get(l.get(i).getKey()), l.get(i).getValue(), 0, null));
        String a = l.get(0).getKey();
        if (l.size() == 1) return a;
        String b = l.get(1).getKey(), ore = " ore";
        if (a.endsWith(ore) && b.endsWith(ore)) a = a.substring(0, a.length() - ore.length());
        return lang.get("site.scene.ore2", "a", a, "b", b);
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
        if (e != null && e.mass) {
            String s = e.words != null ? e.words : t.name;
            return e.trap ? lang.get("site.where.floor", "thing", s) : s;
        }
        int n = seen.size();
        String plural = e != null && e.plural != null ? e.plural : lang.plural(t.name);
        String s;
        if (n >= MANY) {
            s = lang.get(t.cls == BlockClass.PLANT || t.cls == BlockClass.CROP ? "site.thing.patch" : "site.thing.many", "names", plural);
        } else if (n > 1) {
            s = words.number(n) + " " + plural;
        } else {
            s = lone && !t.name.contains(" of ") ? lang.get("site.thing.lone", "name", t.name) : words.article(t.name);
        }
        if (e != null && e.trap) return lang.get("site.where.floor", "thing", s);
        String where = where(seen);
        return where == null ? s : lang.get("site.where." + where, "thing", s);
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
        StringBuilder b = new StringBuilder(words.sentence(lang.get(inside(h.bounds, feet) ? "site.place.in" : "site.place.near",
            "prefab", prefabName(lang, h.prefab))));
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
