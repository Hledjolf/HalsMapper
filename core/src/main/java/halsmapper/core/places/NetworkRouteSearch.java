package halsmapper.core.places;

import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.network.Node;
import halsmapper.core.path.PathOptions;
import halsmapper.core.path.Route;
import halsmapper.core.path.RouteShape;
import halsmapper.core.survey.Surveys;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code findRoute} (contract §6a): the route {@code describeRoute} would put into words, as positions. Uses the
 * {@link NetworkSiteSearch.Cache}'s network, or analyzes one around both ends when the cache has none (as
 * {@link NetworkRouteDescriber} does). No route within the query's limits: the handle answers {@code none}.
 */
public final class NetworkRouteSearch implements Searches.RouteSearch {
    private final NetworkSiteSearch.Cache cache;
    private final NetworkParams params;
    private final Surveys surveys;

    public NetworkRouteSearch(NetworkSiteSearch.Cache cache, NetworkParams params) {
        this(cache, params, null);
    }

    /** With the survey: the graph around both ends comes from the survey's records (V1.1 §2.9), as describeRoute's does. */
    public NetworkRouteSearch(NetworkSiteSearch.Cache cache, NetworkParams params, Surveys surveys) {
        this.cache = cache;
        this.params = params;
        this.surveys = surveys;
    }

    @Override
    public PlaceJob start(ChunkSource world, WorldPos from, String toSiteId, WorldPos to, RouteQuery q) {
        if (toSiteId != null && toSiteId.startsWith(NetworkSiteSearch.SURFACE_PREFIX)) return surfaceRoute(world, from, to, q);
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
                WHY.remove();
                halsmapper.core.world.WorldView view = new halsmapper.core.world.WorldView(world);
                result = route(area.network(), from, toSiteId, to, q, view, ground(world, from.world, view, surveys));
                why = result == null ? WHY.get() : null;
                return Status.DONE;
            }

            private String why;

            @Override
            public String why() {
                return why;
            }

            @Override
            public Object result() {
                return result;
            }
        };
    }

    /** The answer for a network, or null (none). Public for tests and the hunt. {@code end: placement} needs a view. */
    public static Map<String, Object> route(Network net, WorldPos from, String toSiteId, WorldPos to, RouteQuery q) {
        return route(net, from, toSiteId, to, q, null);
    }

    /**
     * A route to one of {@code orSurface}'s spots (HM-D045): overland, straight, a checkpoint at least every
     * {@code maxGap} paces (every 24 without one), each standing on the survey's ground where it knows it; the spot
     * itself last, as {@code end: placement} wants it (the spot is already where the chest stands).
     */
    private PlaceJob surfaceRoute(ChunkSource world, WorldPos from, WorldPos to, RouteQuery q) {
        return new PlaceJob() {
            private Object result;
            private String why;

            @Override
            public Status step(Slice slice) {
                int size = world.sectionSize();
                halsmapper.core.survey.Survey sv = surveys == null ? null : surveys.forWorld(from.world);
                halsmapper.core.geom.Pos a = Grounding.ground(from.pos(),
                    ground(world, from.world, new halsmapper.core.world.WorldView(world), surveys)), b = to.pos();
                int gap = q.maxGap > 0 ? q.maxGap : 24;
                double flat = Math.sqrt((double) (b.x - a.x) * (b.x - a.x) + (double) (b.z - a.z) * (b.z - a.z));
                int legs = Math.max(1, (int) Math.ceil(flat / gap));
                List<Object> nodes = new ArrayList<>();
                long length = 0, climb = 0, drop = 0;
                halsmapper.core.geom.Pos prev = a;
                for (int i = 1; i <= legs; i++) {
                    halsmapper.core.geom.Pos p;
                    if (i == legs) {
                        p = b;
                    } else {
                        int x = a.x + (int) Math.round((double) (b.x - a.x) * i / legs);
                        int z = a.z + (int) Math.round((double) (b.z - a.z) * i / legs);
                        int y = a.y + (int) Math.round((double) (b.y - a.y) * i / legs);
                        halsmapper.core.network.SurveyRecord r = sv == null ? null
                            : sv.store.get(Math.floorDiv(x, size), Math.floorDiv(z, size));
                        if (r != null && r.size == size) {
                            int g = r.heights.groundAt(x, z);
                            if (g != halsmapper.core.world.Heightmap.NONE && g != halsmapper.core.world.Heightmap.UNKNOWN) y = g + 1;
                        }
                        p = new halsmapper.core.geom.Pos(x, y, z);
                    }
                    length += Math.round(Math.sqrt((double) p.dist2(prev)));
                    if (p.y > prev.y) climb += p.y - prev.y;
                    else drop += prev.y - p.y;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("pos", WorldPos.of(from.world, p).toJson());
                    m.put("site", i == legs ? NetworkSiteSearch.SURFACE_PREFIX + b.x + "," + b.y + "," + b.z : null);
                    m.put("kind", i == legs ? "surface" : "waypoint");
                    m.put("overland", true);
                    m.put("distanceFromStart", length);
                    nodes.add(m);
                    prev = p;
                }
                if (length > q.maxLength) {
                    why = "the overland route is " + length + " long, over maxLength " + q.maxLength;
                    return Status.DONE;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("length", length);
                out.put("climb", climb);
                out.put("drop", drop);
                out.put("nodes", nodes);
                // Contract 1.1: the trail over the ground, a light at most every 6 blocks (HM-D062).
                Grounding.Ground g = ground(world, from.world, new halsmapper.core.world.WorldView(world), surveys);
                out.put("trail", trailJson(halsmapper.core.path.Trail.along(groundedLine(a, b, g))));
                result = out;
                return Status.DONE;
            }

            @Override
            public String why() {
                return why;
            }

            @Override
            public Object result() {
                return result;
            }
        };
    }

    /**
     * The ground {@link Grounding} and the overland waypoints read: the survey's heights by column (where a chunk has a
     * clean record) and the live blocks by cell. On the world's thread.
     */
    static Grounding.Ground ground(ChunkSource world, String worldName, halsmapper.core.world.WorldView view, Surveys surveys) {
        halsmapper.core.survey.Survey sv = surveys == null ? null : surveys.forWorld(worldName);
        int size = world.sectionSize();
        return new Grounding.Ground() {
            @Override
            public int ground(int x, int z) {
                if (sv == null) return halsmapper.core.world.Heightmap.UNKNOWN;
                int cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size);
                halsmapper.core.network.SurveyRecord r = sv.store.get(cx, cz);
                if (r == null || r.size != size || sv.store.isDirty(cx, cz)) return halsmapper.core.world.Heightmap.UNKNOWN;
                return r.heights.groundAt(x, z);
            }

            @Override
            public int cell(int x, int y, int z) {
                if (!view.isKnown(x, y, z)) return -1;
                return view.isFilled(x, y, z) ? 1 : 0;
            }
        };
    }

    /** Why the last {@link #route} on this thread answered none, for the log line (HM-D045). */
    private static final ThreadLocal<String> WHY = new ThreadLocal<>();

    private static Map<String, Object> none(String why) {
        WHY.set(why);
        return null;
    }

    /** Most grains the placement spot may take (each reads a section or searches a layer). */
    static final int PLACEMENT_GRAINS = 5000;

    /**
     * As above. With {@code end: placement} (contract 0.6) the last node is the treasure's placement spot in the site,
     * found by the hunt's own placer (V1.2 §2.2: reachable on foot from the route's arrival, never on a ledge, against
     * a wall, Easy's in sight); none (null) when the site has no such spot or there's no view to look in.
     */
    public static Map<String, Object> route(Network net, WorldPos from, String toSiteId, WorldPos to, RouteQuery q,
                                            halsmapper.core.world.WorldView view) {
        return route(net, from, toSiteId, to, q, view, null);
    }

    /** Below this many blocks between the start and the route's first node, there's no overland stretch. */
    static final int OVERLAND_MIN = 6;

    /**
     * As above, with the ground: {@code from} is grounded first ({@link Grounding}), and the overland stretch to the
     * route's first node (a cave mouth, usually) is part of the route (HM-D050): its length counts toward
     * {@code maxLength}, it gets waypoints every {@code maxGap}, standing on the ground where it's known, and the
     * retrace test walks it. {@code ground} may be null (no grounding, waypoints at a straight line's height).
     */
    public static Map<String, Object> route(Network net, WorldPos fromAsked, String toSiteId, WorldPos to, RouteQuery q,
                                            halsmapper.core.world.WorldView view, Grounding.Ground ground) {
        WorldPos from = ground == null ? fromAsked : WorldPos.of(fromAsked.world, Grounding.ground(fromAsked.pos(), ground));
        PathOptions o = PathOptions.defaults();
        o.allowHazard = !q.noHazard;
        // A long fall is a hazard too (playtest 2026-11-16): with noHazard, none over 5 blocks.
        if (q.noHazard) o.maxFall = 5;
        if (q.noSwim) o.swimCost = 1e6;
        Route r = NetworkRouteDescriber.route(net, from, toSiteId, to, o);
        if (r == null) return none("no way on foot in a network of " + net.nodeCount() + " nodes");
        // The walk from the start to the route's first node: overland, straight (the surface leg of a hunt).
        halsmapper.core.geom.Pos first = RouteShape.spot(net.node(r.nodes.get(0)));
        int overland = (int) Math.round(Math.sqrt((double) first.dist2(from.pos())));
        List<halsmapper.core.geom.Pos> walk = new ArrayList<>();
        if (overland > OVERLAND_MIN) {
            walk.add(from.pos());
        } else {
            overland = 0;
        }
        int length = overland + r.length;
        if (length > q.maxLength) return none("the route is " + length + " long (" + overland + " of it overland), over maxLength " + q.maxLength);
        if (q.noSwim && swims(net, r)) return none("the only route swims");
        walk.addAll(r.polyline.isEmpty() ? List.of(first) : r.polyline);
        if (overland > 0 && !walk.get(1).equals(first)) walk.add(1, first);
        boolean retraces = !"off".equals(q.outward) && RouteShape.retraces(walk);
        if ("true".equals(q.outward) && retraces) return none("retraces: the route comes back within " + RouteShape.RETRACE_NEAR
            + " blocks of where it was more than " + RouteShape.RETRACE_AFTER + " paces before");
        int[] d = RouteShape.distances(net, r, from.pos());
        List<Integer> keep = new ArrayList<>();
        if ("all".equals(q.checkpoints)) {
            for (int i = 0; i < d.length; i++) keep.add(i);
        } else {
            List<Integer> rec = RouteShape.records(d, RouteShape.RECORD_STEP);
            keep = "number".equals(q.checkpoints) ? RouteShape.thin(rec, d, q.count) : rec;
            if (q.maxGap > 0) {
                // Contract 0.6, amended (HM-D043; QG-040: a route dropping 44 blocks into a cave came back with only
                // its site): the cave mouth is always a checkpoint, and no stretch between checkpoints is longer than
                // maxGap along the route.
                keep = new ArrayList<>(keep);
                for (int i = 0; i < r.nodes.size(); i++) {
                    Node n = net.node(r.nodes.get(i));
                    if (n != null && n.type == halsmapper.core.network.NodeType.ENTRANCE) {
                        if (!keep.contains(i)) keep.add(i);
                        break;
                    }
                }
                // Reached overland: where the walk arrives (the cave mouth) is a checkpoint too.
                if (overland > 0 && !keep.contains(0)) keep.add(0);
                java.util.Collections.sort(keep);
                keep = halsmapper.core.hunt.SitePicker.fillGaps(net, r, keep, q.maxGap);
            }
            // The list runs from `from` to `to` (contract §6a): the destination is always last, record or not.
            if (d.length > 0 && !keep.contains(d.length - 1)) keep.add(d.length - 1);
        }
        halsmapper.core.geom.Pos placement = null;
        if ("placement".equals(q.end)) {
            if (view == null || r.nodes.isEmpty()) return none("no world view for the placement");
            Node site = net.node(r.nodes.get(r.nodes.size() - 1));
            halsmapper.core.hunt.HuntMode mode = halsmapper.core.hunt.HuntMode.byId(q.mode);
            halsmapper.core.hunt.TreasurePlacer.Planner p = new halsmapper.core.hunt.TreasurePlacer.Planner(view, site, r,
                mode == null ? halsmapper.core.hunt.HuntMode.EASY : mode, new halsmapper.core.hunt.HuntSettings());
            for (int g = 0; g < PLACEMENT_GRAINS && !p.step(); g++) {
                // a grain per call
            }
            placement = p.spot();
            if (placement == null) return none("no spot for the chest in the site (" + p.diag + ")");
            if (!keep.contains(d.length - 1)) keep.add(d.length - 1);
        }
        List<Object> nodes = new ArrayList<>();
        // The overland stretch's waypoints, every maxGap paces, before the route's own nodes.
        if (overland > 0 && q.maxGap > 0 && !"all".equals(q.checkpoints)) {
            halsmapper.core.geom.Pos a = from.pos();
            int legs = (int) Math.ceil((double) overland / q.maxGap);
            for (int k = 1; k < legs; k++) {
                int x = a.x + (int) Math.round((double) (first.x - a.x) * k / legs);
                int z = a.z + (int) Math.round((double) (first.z - a.z) * k / legs);
                int y = a.y + (int) Math.round((double) (first.y - a.y) * k / legs);
                if (ground != null) {
                    int g = ground.ground(x, z);
                    if (g != halsmapper.core.world.Heightmap.NONE && g != halsmapper.core.world.Heightmap.UNKNOWN) y = g + 1;
                }
                halsmapper.core.geom.Pos w = new halsmapper.core.geom.Pos(x, y, z);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pos", WorldPos.of(from.world, w).toJson());
                m.put("site", null);
                m.put("kind", "waypoint");
                m.put("overland", true);
                m.put("distanceFromStart", (long) w.distance(a));
                nodes.add(m);
            }
        }
        int prev = -1;
        for (int i : keep) {
            // Contract 0.6, amended: a stretch still longer than maxGap with no node in it gets waypoints along the
            // route's path, every maxGap paces (kind "waypoint", no site id).
            if (!"all".equals(q.checkpoints) && q.maxGap > 0 && prev >= 0 && i - prev >= 1) {
                for (halsmapper.core.geom.Pos w : waypoints(net, r, prev, i, q.maxGap)) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("pos", WorldPos.of(from.world, w).toJson());
                    m.put("site", null);
                    m.put("kind", "waypoint");
                    m.put("overland", overland(net, r.edges.get(i - 1)));
                    m.put("distanceFromStart", (long) w.distance(from.pos()));
                    nodes.add(m);
                }
            }
            prev = i;
            Node n = net.node(r.nodes.get(i));
            Map<String, Object> m = new LinkedHashMap<>();
            boolean last = placement != null && i == d.length - 1;
            m.put("pos", WorldPos.of(from.world, last ? placement : RouteShape.spot(n)).toJson());
            m.put("site", n.id);
            m.put("kind", n.type.id());
            m.put("overland", i > 0 ? overland(net, r.edges.get(i - 1)) : overland > 0);
            m.put("distanceFromStart", (long) d[i]);
            nodes.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("length", (long) length);
        out.put("retraces", retraces);
        out.put("climb", (long) r.climb);
        out.put("drop", (long) r.drop);
        out.put("nodes", nodes);
        // Contract 1.1 (HM-D062): the trail, from `from` to the last node, over the walk to the cave and then along
        // the route's own path.
        List<halsmapper.core.geom.Pos> path = new ArrayList<>();
        if (overland > 0) path.addAll(groundedLine(from.pos(), first, ground));
        else path.add(from.pos());
        path.add(first);
        path.addAll(r.polyline);
        halsmapper.core.geom.Pos end = placement != null ? placement : RouteShape.spot(net.node(r.nodes.get(r.nodes.size() - 1)));
        path.add(end);
        out.put("trail", trailJson(halsmapper.core.path.Trail.along(path)));
        return out;
    }

    /**
     * The straight line from {@code a} to {@code b} a block at a time, each point standing on the ground where it's
     * known ({@code ground} may be null: then at the line's own height). The ends are as given.
     */
    static List<halsmapper.core.geom.Pos> groundedLine(halsmapper.core.geom.Pos a, halsmapper.core.geom.Pos b, Grounding.Ground ground) {
        List<halsmapper.core.geom.Pos> line = RouteShape.densify(List.of(a, b), 1);
        if (ground == null) return line;
        List<halsmapper.core.geom.Pos> out = new ArrayList<>();
        for (int i = 0; i < line.size(); i++) {
            halsmapper.core.geom.Pos p = line.get(i);
            if (i > 0 && i < line.size() - 1) {
                int g = ground.ground(p.x, p.z);
                if (g != halsmapper.core.world.Heightmap.NONE && g != halsmapper.core.world.Heightmap.UNKNOWN) p = new halsmapper.core.geom.Pos(p.x, g + 1, p.z);
            }
            out.add(p);
        }
        return out;
    }

    /** Trail points as the contract's {@code { x, y, z }}. */
    static List<Object> trailJson(List<halsmapper.core.geom.Pos> trail) {
        List<Object> out = new ArrayList<>();
        for (halsmapper.core.geom.Pos p : trail) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("x", (long) p.x);
            m.put("y", (long) p.y);
            m.put("z", (long) p.z);
            out.add(m);
        }
        return out;
    }

    /**
     * Points along the route's path between route nodes {@code a} and {@code b} (exclusive), every {@code gap} paces,
     * when that stretch is longer than {@code gap}; none otherwise. A point is the path cell nearest each mark.
     */
    static List<halsmapper.core.geom.Pos> waypoints(Network net, Route r, int a, int b, int gap) {
        List<halsmapper.core.geom.Pos> pts = new ArrayList<>();
        // From checkpoint to checkpoint: a node's checkpoint is its floor spot, which in a big chamber can be well
        // away from where its tunnels end (2026-11-19: a 34-block gap to a chamber's floor 18 blocks below the tunnel).
        Node from = net.node(r.nodes.get(a)), to = net.node(r.nodes.get(b));
        if (from != null) pts.add(RouteShape.spot(from));
        for (int e = a; e < b; e++) {
            Edge edge = net.edge(r.edges.get(e));
            if (edge == null) continue;
            List<halsmapper.core.geom.Pos> leg = halsmapper.core.path.PathFinder.leg(net, edge, !r.reversed.get(e));
            for (halsmapper.core.geom.Pos p : leg) {
                if (pts.isEmpty() || !pts.get(pts.size() - 1).equals(p)) pts.add(p);
            }
        }
        if (to != null && (pts.isEmpty() || !pts.get(pts.size() - 1).equals(RouteShape.spot(to)))) pts.add(RouteShape.spot(to));
        List<halsmapper.core.geom.Pos> out = new ArrayList<>();
        if (pts.size() < 2) return out;
        // A block at a time, so a mark lands where it should: an edge's path may be stored as a few far-apart points,
        // and the next one past a mark could be 40 blocks on (2026-11-19, QuestGenerator's release-candidate world).
        pts = halsmapper.core.path.RouteShape.densify(pts, 1);
        double total = 0;
        for (int k = 1; k < pts.size(); k++) total += Math.sqrt(pts.get(k).dist2(pts.get(k - 1)));
        if (total <= gap) return out;
        int count = (int) Math.ceil(total / gap) - 1;
        double step = total / (count + 1), next = step, run = 0;
        for (int k = 1; k < pts.size() && out.size() < count; k++) {
            double seg = Math.sqrt(pts.get(k).dist2(pts.get(k - 1)));
            run += seg;
            while (run >= next && out.size() < count) {
                out.add(pts.get(k));
                next += step;
            }
        }
        return out;
    }

    private static boolean overland(Network net, String edgeId) {
        Edge e = net.edge(edgeId);
        return e != null && e.kind == EdgeKind.SURFACE;
    }

    private static boolean swims(Network net, Route r) {
        if (r.swimLength > 0) return true;
        for (String id : r.edges) {
            Edge e = net.edge(id);
            if (e != null && e.kind == EdgeKind.SWIM) return true;
        }
        return false;
    }
}
