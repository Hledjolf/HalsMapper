package halsmapper.core.places;

import halsmapper.core.describe.SiteContext;
import halsmapper.core.directions.Directions;
import halsmapper.core.directions.PathDescriber;
import halsmapper.core.lang.Lang;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Network;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.path.PathFinder;
import halsmapper.core.path.PathOptions;
import halsmapper.core.path.Route;
import halsmapper.core.survey.Surveys;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;

import java.util.List;
import java.util.Map;

/**
 * {@code describeRoute} (contract §6, design V1.2 §1.6 with {@code fromStart}): a route from the network (the
 * {@link NetworkSiteSearch.Cache}'s, or one analyzed around both ends when the cache has none), on foot, in words.
 * Riddle wordings are picked by hashing the route's node ids, so the same route gives the same words. No route:
 * the handle answers {@code none}.
 */
public final class NetworkRouteDescriber implements Searches.RouteDescriber {
    private final NetworkSiteSearch.Cache cache;
    private final NetworkParams params;
    private final NetworkSiteDescriber.Langs langs;
    private final NetworkSiteDescriber.Regions regions;

    private final Surveys surveys;

    /** {@code langs} must load the {@code site} and {@code directions} areas. */
    public NetworkRouteDescriber(NetworkSiteSearch.Cache cache, NetworkParams params, NetworkSiteDescriber.Langs langs,
                                 NetworkSiteDescriber.Regions regions) {
        this(cache, params, langs, regions, null);
    }

    /** With the survey: the graph around both ends comes from the survey's records (V1.1 §2.9). */
    public NetworkRouteDescriber(NetworkSiteSearch.Cache cache, NetworkParams params, NetworkSiteDescriber.Langs langs,
                                 NetworkSiteDescriber.Regions regions, Surveys surveys) {
        this.cache = cache;
        this.params = params;
        this.langs = langs;
        this.regions = regions;
        this.surveys = surveys;
    }

    @Override
    public List<String> styles() {
        return List.of(Directions.DETAILED, Directions.TERSE, Directions.RIDDLE);
    }

    @Override
    public PlaceJob start(ChunkSource world, WorldPos from, String toSiteId, WorldPos to, String style, String forPlayer) {
        final RouteArea area = new RouteArea(world, from, toSiteId, to, cache, params, surveys);
        return new PlaceJob() {
            private Object result;

            @Override
            public java.util.function.Supplier<Object> computation() {
                return area.computation();
            }

            @Override
            public String failure() {
                return area.failure();
            }

            @Override
            public Status step(Slice slice) {
                Status s = area.step(slice);
                if (s != Status.DONE) return s;
                Network net = area.network();
                Route r = route(net, from, toSiteId, to, PathOptions.defaults());
                if (r == null) return Status.DONE;
                Lang lang = langs.forPlayer(forPlayer);
                PathDescriber.Options o = new PathDescriber.Options();
                o.style = style;
                o.seed = String.join("|", r.nodes);
                SiteContext ctx = new SiteContext();
                ctx.network = net;
                if (regions != null) {
                    Map<String, Integer> reg = regions.exposedAround(from.world, to.x, to.z);
                    if (reg != null) ctx.region.putAll(reg);
                }
                o.ctx = ctx;
                Directions d = new PathDescriber(lang, world.blocks(), null).describe(net, r, o);
                result = d.toJson(from.world, lang.lang());
                return Status.DONE;
            }

            @Override
            public Object result() {
                return result;
            }
        };
    }

    /**
     * The route from a position to a site (or a position) in a network: the target is the site's node when the
     * network has it, else the node nearest {@code to}; the start is a node that can reach the target
     * ({@link PathFinder#snapStart}), not merely the nearest one. Null when there's none.
     */
    static Route route(Network net, WorldPos from, String toSiteId, WorldPos to, PathOptions o) {
        String target = toSiteId != null && net.node(toSiteId) != null ? toSiteId
            : PathFinder.resolve(net, PathFinder.End.pos(to.pos()), null);
        if (target == null) return null;
        String start = PathFinder.snapStart(net, from.pos(), target, o);
        if (start == null) return null;
        return PathFinder.find(net, start, target, o);
    }
}
