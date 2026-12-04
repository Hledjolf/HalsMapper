package halsmapper.core.places;

import halsmapper.core.describe.Description;
import halsmapper.core.describe.Fact;
import halsmapper.core.describe.NodeLocator;
import halsmapper.core.describe.SiteContext;
import halsmapper.core.describe.SiteDescriber;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.markers.WorldPos;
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
 * All three choose what to mention with {@link SiteDescriber}. The {@link Langs} must have the {@code site} and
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

    /** {@code surveys} may be null: then only site ids and the cached network name a place. */
    public NetworkSiteDescriber(NetworkSiteSearch.Cache cache, Langs langs, Regions regions, Surveys surveys) {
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

        @Override
        public Supplier<Object> computation() {
            return area == null ? null : area.computation();
        }

        @Override
        public Status step(Slice slice) {
            Node node = area == null ? cache.node(siteId) : null;
            if (node != null) return describe(node, cache.networkOf(siteId));
            Network net;
            Survey sv = surveys == null ? null : surveys.forWorld(pos.world);
            int size = world.sectionSize();
            int cx = Math.floorDiv(pos.x, size), cz = Math.floorDiv(pos.z, size);
            if (area == null && sv != null && sv.store.has(cx, cz)) {
                area = new AreaJob(sv, cx - REGION_CHUNKS, cz - REGION_CHUNKS, cx + REGION_CHUNKS, cz + REGION_CHUNKS, surveys.noWorkers());
            }
            if (area != null) {
                Status s = area.step(slice);
                if (s == Status.CONTINUE || s == Status.COMPUTE) return s;
                net = s == Status.DONE ? area.network() : null;
            } else {
                net = cache.get(pos.world);
            }
            Heights heights = new Heights(new WorldView(world));
            Pos at = pos.pos();
            if (net != null) {
                Pos start = heights.view().isOpen(at.x, at.y, at.z) ? at : at.offset(0, 1, 0);
                FloodFill.Result fill = FloodFill.fill(heights, start, new FloodFill.Options());
                NodeLocator.Place in = fill.size() == 0 ? null
                    : NodeLocator.at(net, start, fill, heights.outside(start.x, start.y, start.z));
                if (in != null && in.node != null) return describe(in.node, net);
                if (in != null) {
                    Lang lang = langs.forPlayer(forPlayer);
                    SiteContext ctx = new SiteContext();
                    ctx.region.putAll(region(pos.world, pos.x, pos.z, net));
                    Description d = new SiteDescriber(lang, world.blocks()).describe(in.edge, net, ctx, style);
                    return done(d.text, d.facts, false, lang, "the passage " + in.edge.id);
                }
            }
            Lang lang = langs.forPlayer(forPlayer);
            DescribeHere.Description d = DescribeHere.describe(heights, at, region(pos.world, pos.x, pos.z, net), lang, style);
            if (d == null) return Status.DONE;
            return done(d.text, d.facts, true, lang, net == null ? "the open space (not surveyed)" : "the open space (in no surveyed place)");
        }

        private Status describe(Node node, Network net) {
            Lang lang = langs.forPlayer(forPlayer);
            SiteContext ctx = new SiteContext();
            ctx.network = net;
            ctx.region.putAll(region(pos.world, node.pos.x, node.pos.z, net));
            Description d = new SiteDescriber(lang, world.blocks()).describe(node, ctx, style);
            return done(d.text, d.facts, false, lang, "the place " + node.id);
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
