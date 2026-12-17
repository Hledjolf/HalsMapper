package halsmapper.core.places;

import halsmapper.core.describe.DescriberData;
import halsmapper.core.describe.Description;
import halsmapper.core.describe.Fact;
import halsmapper.core.describe.NodeLocator;
import halsmapper.core.describe.Scene;
import halsmapper.core.describe.SiteContext;
import halsmapper.core.describe.SiteDescriber;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Edge;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.space.DescribeHere;
import halsmapper.core.space.FloodFill;
import halsmapper.core.space.Heights;
import halsmapper.core.survey.AreaJob;
import halsmapper.core.survey.Survey;
import halsmapper.core.survey.Surveys;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * {@code describeSite} (contract §6), and so {@code /hm describe}: the one way a place is put into words.
 * <ol>
 *   <li>A site id names a node in the {@link NetworkSiteSearch.Cache}: that node.</li>
 *   <li>Otherwise the node or passage the position is in, from the survey ({@link NodeLocator#at}). {@code /hm describe}
 *       has no site id, so this is what players see (HM-D070).</li>
 *   <li>Where the survey hasn't reached, or the position is in neither: the open space there ({@link DescribeHere}).</li>
 * </ol>
 * That gives the shape. What else there is to say is what the viewer sees ({@link Scene}, V1.1 §4.3); where their ground
 * isn't loaded, what the survey recorded ({@link SiteDescriber}). The {@link Langs} must have the {@code site} and
 * {@code describe} areas loaded.
 */
public final class NetworkSiteDescriber implements Searches.SiteDescriber {
    /** Port: the words for a player (their language), or the server's when the player is null. */
    public interface Langs {
        Lang forPlayer(String player);
    }

    /** Port: the region's exposed-block histogram around a position (the inventory's); an empty map if none. */
    public interface Regions {
        Map<String, Integer> exposedAround(String world, int x, int z);
    }

    /** Chunks each way that count as "the region", and that the surveyed area looked at reaches. */
    public static final int REGION_CHUNKS = 2;
    /** Fewer exposed cells than this in the inventory is too little to compare with: the surveyed walls are used. */
    static final long REGION_ENOUGH = 5000;

    private final NetworkSiteSearch.Cache cache;
    private final Langs langs;
    private final Regions regions;
    private final Surveys surveys;

    private final DescriberData data;
    private final PrefabPlacesSearch.Index prefabs;
    /** Optional, set by the adapter: signs of life, landmark names, and who hears of a description. */
    public volatile halsmapper.core.describe.Life life;
    public volatile halsmapper.core.describe.Places places;
    public volatile java.util.function.Consumer<Described> described;

    /** A description a player was given: for the {@code halsmapper.described} event (V1.2 §2.10.1). */
    public static final class Described {
        public final String player, world, site, landmark;
        public final Pos pos;
        public final List<String> signs;

        Described(String player, String world, Pos pos, String site, String landmark, List<String> signs) {
            this.player = player;
            this.world = world;
            this.pos = pos;
            this.site = site;
            this.landmark = landmark;
            this.signs = signs;
        }
    }

    /** {@code surveys} may be null: then only site ids and the cached network name a place. */
    public NetworkSiteDescriber(NetworkSiteSearch.Cache cache, Langs langs, Regions regions, Surveys surveys) {
        this(cache, langs, regions, surveys, DescriberData.none(), null);
    }

    /** {@code data}: the mod data descriptions use. {@code prefabs} may be null: then no prefab is named. */
    public NetworkSiteDescriber(NetworkSiteSearch.Cache cache, Langs langs, Regions regions, Surveys surveys, DescriberData data,
                                PrefabPlacesSearch.Index prefabs) {
        this.data = data;
        this.prefabs = prefabs;
        this.cache = cache;
        this.langs = langs;
        this.regions = regions;
        this.surveys = surveys;
    }

    @Override
    public List<String> styles() {
        return List.of("detailed", "terse");
    }

    @Override
    public PlaceJob start(ChunkSource world, String siteId, WorldPos pos, String style, String forPlayer) {
        return new Job(world, siteId, pos, style, forPlayer);
    }

    /** What's common around (x, z): the inventory's count, or the network's own walls where that has too little. */
    private Map<String, Integer> region(String world, int x, int z, Network net) {
        Map<String, Integer> r = regions == null ? new LinkedHashMap<>() : regions.exposedAround(world, x, z);
        long total = 0;
        for (int n : r.values()) total += n;
        if (total >= REGION_ENOUGH || net == null) return r;
        Map<String, Integer> walls = new LinkedHashMap<>();
        for (Node n : net.nodes()) {
            for (Map.Entry<String, Integer> e : n.exposed.entrySet()) walls.merge(e.getKey(), e.getValue(), Integer::sum);
        }
        return walls.isEmpty() ? r : walls;
    }

    private final class Job implements PlaceJob {
        private final ChunkSource world;
        private final String siteId;
        private final WorldPos pos;
        private final String style;
        private final String forPlayer;
        private AreaJob area;
        private Object result;
        private String said;

        Job(ChunkSource world, String siteId, WorldPos pos, String style, String forPlayer) {
            this.world = world;
            this.siteId = siteId;
            this.pos = pos;
            this.style = style;
            this.forPlayer = forPlayer;
        }

        /** Finding the place, then the prefabs around the viewer, then looking. */
        private int stage;
        private Network net;
        private Heights heights;
        private Pos viewer;
        private FloodFill.Result fill;
        private Lang lang;
        private Scene scene;
        private PrefabsNear hits;
        private String lead;
        /** The lead says which way the place goes: a comma follows. */
        private boolean longLead;
        private Fact shape;
        private List<Fact> distinct;
        private Network inNet;
        private Node inNode;
        /** The whole answer without a look at the blocks: for {@code terse}, and where the viewer's ground isn't loaded. */
        private Description plain;
        private boolean openSpace;
        private String what;

        @Override
        public Supplier<Object> computation() {
            if (stage == 0) return area == null ? null : area.computation();
            return hits == null ? null : hits.computation();
        }

        @Override
        public Status step(Slice slice) {
            while (true) {
                Status s = grain(slice);
                if (s != null) return s;
                if (slice.expired()) return Status.CONTINUE;
            }
        }

        /** One grain; null to go on. */
        private Status grain(Slice slice) {
            switch (stage) {
                case 0: {
                    lang = langs.forPlayer(forPlayer);
                    Node node = area == null ? cache.node(siteId) : null;
                    heights = new Heights(new WorldView(world));
                    if (node != null) {
                        viewer = node.floor != null ? node.floor : node.pos;
                        place(node, cache.networkOf(siteId));
                        stage = 3;
                        return null;
                    }
                    Status s = network(slice);
                    if (s != null) return s;
                    viewer = pos.pos();
                    stage = 1;
                    return null;
                }
                case 1: {
                    if (!near(viewer)) return null;
                    Pos start = heights.view().isOpen(viewer.x, viewer.y, viewer.z) ? viewer : viewer.offset(0, 1, 0);
                    fill = FloodFill.fill(heights, start, new FloodFill.Options().standingAt(heights, start));
                    stage = 2;
                    return null;
                }
                case 2: {
                    Pos p = fill.start;
                    NodeLocator.Place in = net == null || fill.size() == 0 ? null : NodeLocator.at(net, p, fill, heights.outside(p.x, p.y, p.z));
                    if (in != null && in.node != null) place(in.node, net);
                    else if (in != null) passage(in.edge);
                    else if (!here()) return Status.DONE;
                    stage = 3;
                    return null;
                }
                case 3: {
                    // What a player sees, when it's asked for and there's ground there to look at.
                    if ("terse".equals(style) || !heights.view().isKnown(viewer.x, viewer.y, viewer.z)) return done(plain.text, plain.facts, openSpace, lang, what);
                    if (!near(viewer)) return null;
                    scene = new Scene(heights, viewer, lang, data).in(inNet, inNode).viewer(pos.world, forPlayer, life, places)
                        .region(() -> region(pos.world, viewer.x, viewer.z, inNet != null ? inNet : net));
                    hits = new PrefabsNear(world, prefabs, pos.world, viewer);
                    stage = 4;
                    return null;
                }
                case 4: {
                    Status s = hits.step(slice);
                    if (s != Status.DONE) return s;
                    scene.prefabs(hits.hits());
                    stage = 5;
                    return null;
                }
                default: {
                    if (!scene.step()) return null;
                    Description d = scene.empty() ? plain : scene.describe(lead, longLead, shape, distinct);
                    java.util.function.Consumer<Described> tell = described;
                    if (tell != null && forPlayer != null && !scene.empty()) {
                        tell.accept(new Described(forPlayer, pos.world, viewer, inNode == null ? null : inNode.id, scene.landmark(), new ArrayList<>(scene.signs)));
                    }
                    return done(d.text, d.facts, openSpace, lang, what);
                }
            }
        }

        /** The survey's network around the position, or the cached one; null when it's there (or there is none). */
        private Status network(Slice slice) {
            Survey sv = surveys == null ? null : surveys.forWorld(pos.world);
            int size = world.sectionSize();
            int cx = Math.floorDiv(pos.x, size), cz = Math.floorDiv(pos.z, size);
            if (area == null && sv != null && sv.store.has(cx, cz)) {
                area = new AreaJob(sv, cx - REGION_CHUNKS, cz - REGION_CHUNKS, cx + REGION_CHUNKS, cz + REGION_CHUNKS, surveys.noWorkers());
            }
            if (area == null) {
                net = cache.get(pos.world);
                return null;
            }
            Status s = area.step(slice);
            if (s == Status.CONTINUE || s == Status.COMPUTE) return s;
            net = s == Status.DONE ? area.network() : null;
            return null;
        }

        /** The heightmaps a look from here reads, a section a grain; true when they're in. */
        private boolean near(Pos p) {
            int size = world.sectionSize(), r = new FloodFill.Options().maxDistance;
            for (int cz = Math.floorDiv(p.z - r, size); cz <= Math.floorDiv(p.z + r, size); cz++) {
                for (int cx = Math.floorDiv(p.x - r, size); cx <= Math.floorDiv(p.x + r, size); cx++) {
                    if (!heights.ready(cx * size, cz * size)) return false;
                }
            }
            return true;
        }

        private SiteDescriber words() {
            return new SiteDescriber(lang, world.blocks(), data);
        }

        private void place(Node node, Network network) {
            SiteContext ctx = new SiteContext();
            ctx.network = network;
            ctx.region.putAll(region(pos.world, node.pos.x, node.pos.z, network));
            SiteDescriber d = words();
            plain = d.describe(node, ctx, style);
            lead = d.lead(node, network);
            longLead = !lead.equals(d.nounPhrase(node, true));
            shape = plain.facts.get(0);
            distinct = d.facts(node, ctx);
            inNet = network;
            inNode = node;
            what = "the place " + node.id;
        }

        private void passage(Edge edge) {
            SiteContext ctx = new SiteContext();
            ctx.region.putAll(region(pos.world, pos.x, pos.z, net));
            SiteDescriber d = words();
            plain = d.describe(edge, net, ctx, style);
            lead = d.lead(edge, net);
            longLead = true;
            shape = plain.facts.get(0);
            distinct = List.of();
            what = "the passage " + edge.id;
        }

        /** The open space; false when there is none. */
        private boolean here() {
            DescribeHere.Description d = DescribeHere.describe(heights, viewer, region(pos.world, pos.x, pos.z, net), lang, style);
            if (d == null) return false;
            plain = new Description(d.text, d.facts);
            lead = d.lead;
            shape = d.facts.get(0);
            distinct = d.facts;
            openSpace = true;
            what = net == null ? "the open space (not surveyed)" : "the open space (in no surveyed place)";
            return true;
        }

        private Status done(String words, List<Fact> facts, boolean openSpace, Lang lang, String what) {
            Map<String, Object> text = new LinkedHashMap<>();
            text.put("text", words);
            text.put("lang", lang.lang());
            List<Object> list = new ArrayList<>();
            for (Fact f : facts) {
                Map<String, Object> fm = new LinkedHashMap<>();
                fm.put("kind", openSpace ? openSpaceKind(f) : f.kind.name().toLowerCase(Locale.ROOT));
                fm.put("key", f.key);
                list.add(fm);
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("text", text);
            r.put("facts", list);
            result = r;
            // The server log gets every sentence, with what it describes: the game doesn't log a command's reply.
            said = "\"" + words + "\" from " + what;
            return Status.DONE;
        }

        @Override
        public Object result() {
            return result;
        }

        @Override
        public String said() {
            return said;
        }
    }

    /** The fact kinds an open space has answered with since 1.0 (contract §6's conformance cases). */
    private static String openSpaceKind(Fact f) {
        switch (f.kind) {
            case POOL: return "fluid";
            case FURNISHING: return "clutter";
            default: return f.kind.name().toLowerCase(Locale.ROOT);
        }
    }
}
