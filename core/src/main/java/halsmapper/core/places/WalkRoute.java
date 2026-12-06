package halsmapper.core.places;

import halsmapper.core.describe.NodeLocator;
import halsmapper.core.directions.OverlandRoute;
import halsmapper.core.directions.SurfaceSource;
import halsmapper.core.geom.Pos;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Edge;
import halsmapper.core.network.Network;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.path.PathFinder;
import halsmapper.core.path.PathOptions;
import halsmapper.core.path.Route;
import halsmapper.core.path.RouteShape;
import halsmapper.core.space.FloodFill;
import halsmapper.core.space.Heights;
import halsmapper.core.survey.Surveys;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.Heightmap;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * {@code /hm route to}: the way from where a player stands to any position, through the caves, over the ground, or both
 * (1.0.2, HM-D079). Up to 1.0.1 both ends were snapped to the nearest place in the network in a straight line, so a
 * route from a cave to a camp on the surface ended in the rock under the camp.
 *
 * <ol>
 *   <li>Each end is at the surface, or underground (terrain above it).</li>
 *   <li>Both at the surface: over open ground ({@link OverlandRoute}).</li>
 *   <li>Both underground and joined: through the caves.</li>
 *   <li>Otherwise an underground end is taken to the cave mouths it's joined to, and the ground is crossed between the
 *       mouth and the other end. The cheapest pairs are tried first, until one has a way over the ground.</li>
 *   <li>Nothing found, with an end at the surface: once more with that end in the network if it's in a place there (a
 *       ravine's floor is open to the sky, but its walls can't be climbed).</li>
 * </ol>
 *
 * <p>The caves come from the survey, so ground already surveyed isn't analyzed again. Step it on the world's thread.
 */
public final class WalkRoute implements Stepper {
    /** One stretch, through the caves (with the network it runs over) or over open ground ({@code net} null). */
    public static final class Leg {
        public final Route route;
        public final Network net;

        Leg(Route route, Network net) {
            this.route = route;
            this.net = net;
        }

        public boolean overland() {
            return net == null;
        }
    }

    /** Blocks around an underground end in which cave mouths are looked for, tried in turn until there is one. */
    static final int[] MOUTH_RADIUS = {96, 192, 384};
    /** A cave with a place this near the edge of the area may go on past it. */
    static final int EDGE = 32;
    /** Two underground ends further apart than this aren't looked for in one stretch of cave. */
    static final int CAVE_APART = 512;
    /** A target inside rock (an ore): the way may end at a place this near it. {@link #gap} says how far off. */
    static final int TARGET_REACH = 32;
    /** A player the survey has no place for, in a nook: the nearest place this near. */
    static final int START_REACH = 12;
    /** An end at the surface counts as at a cave mouth this near. */
    static final int AT_MOUTH = 8;
    /** Cave mouths kept for each end, and pairs of them tried over the ground. */
    static final int KEEP = 4, TRIES = 8;

    /** Where an end is in the network: a node, the way between it and the position, and how far off it is in rock. */
    private static final class Anchor {
        final Node node;
        /** Points from the end's position toward the node, both left out; empty inside the node. */
        final List<Pos> walk;
        final int gap;

        Anchor(Node node, List<Pos> walk, int gap) {
            this.node = node;
            this.walk = walk;
            this.gap = gap;
        }
    }

    /** A way between an underground end and the open: the cave leg (null for an end at the surface) and where it's open. */
    private static final class Door {
        final Leg leg;
        final Pos spot;
        final double cost;
        final int gap;

        Door(Leg leg, Pos spot, double cost, int gap) {
            this.leg = leg;
            this.spot = spot;
            this.cost = cost;
            this.gap = gap;
        }
    }

    private static final class Pair {
        final Door out;
        final Door in;
        final double cost;

        Pair(Door out, Door in) {
            this.out = out;
            this.in = in;
            this.cost = out.cost + in.cost + flat(out.spot, in.spot);
        }
    }

    private enum Phase { ENDS, JOINT, DOORS, PAIRS, OVER }

    private final ChunkSource world;
    private final String worldName;
    private final SurfaceSource surface;
    private final Surveys surveys;
    private final NetworkParams params;
    private final Pos[] ends;
    private final PathOptions opt = PathOptions.defaults();

    private Phase phase = Phase.ENDS;
    private int at;
    private final boolean[] under = new boolean[2];
    /** An end at the surface, looked for in the network on the second try: only a place it's really in counts. */
    private final boolean[] strict = new boolean[2];
    private boolean again;
    private RouteArea area;
    /** The cave {@link #mouths} last looked in runs to the edge of the area: a wider one may hold its mouth. */
    private boolean goesOn;
    private int ring;
    private final List<List<Door>> doors = new ArrayList<>();
    private List<Pair> pairs;
    private OverlandRoute over;
    private String failure;

    private final List<Leg> legs = new ArrayList<>();
    private int gap;

    public WalkRoute(ChunkSource world, String worldName, SurfaceSource surface, Surveys surveys, NetworkParams params, Pos from, Pos to) {
        this.world = world;
        this.worldName = worldName;
        this.surface = surface;
        this.surveys = surveys;
        this.params = params;
        this.ends = new Pos[] {from, to};
    }

    // --- the answer, once done -----------------------------------------------------------------------------------

    /** The stretches in walking order; empty when there's no way. */
    public List<Leg> legs() {
        return legs;
    }

    /** How far the way's end is from the target, when the target is in rock beside it; 0 when it's reached. */
    public int gap() {
        return gap;
    }

    public int length() {
        int n = 0;
        for (Leg l : legs) n += l.route.length;
        return n;
    }

    public int climb() {
        int n = 0;
        for (Leg l : legs) n += l.route.climb;
        return n;
    }

    public int drop() {
        int n = 0;
        for (Leg l : legs) n += l.route.drop;
        return n;
    }

    public boolean provisional() {
        for (Leg l : legs) if (l.route.provisional) return true;
        return false;
    }

    // --- the job -------------------------------------------------------------------------------------------------

    @Override
    public String failure() {
        return failure;
    }

    @Override
    public Supplier<Object> computation() {
        return area == null ? null : area.computation();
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
        switch (phase) {
            case ENDS: {
                Pos p = ends[at];
                if (!surface.ready(p.x, p.z)) return null;
                under[at] = underground(p);
                if (++at < 2) return null;
                start();
                return null;
            }
            case JOINT: {
                Status s = network(slice, ends[0], ends[1], RouteArea.MARGIN);
                if (s != Status.DONE) return s;
                if (!looked(0) || !looked(1)) return null;
                Network net = area.network();
                area = null;
                if (through(net)) return Status.DONE;
                phase = Phase.DOORS;
                return null;
            }
            case DOORS: {
                int end = doors.size();
                if (end == 2) {
                    pair();
                    phase = Phase.PAIRS;
                    return null;
                }
                if (!under[end]) {
                    doors.add(List.of(new Door(null, ends[end], 0, 0)));
                    return null;
                }
                Status s = network(slice, ends[end], ends[end], MOUTH_RADIUS[ring]);
                if (s != Status.DONE) return s;
                if (!looked(end)) return null;
                List<Door> found = mouths(area.network(), end);
                area = null;
                if (found.isEmpty() && goesOn && wider()) return null;
                ring = 0;
                // No cave mouth, but hardly under the ground at all: a hollow under a bank, or a house of stone.
                if (found.isEmpty() && OverlandRoute.atSurface(surface.ground(ends[end].x, ends[end].z), ends[end].y)) {
                    found = List.of(new Door(null, ends[end], 0, 0));
                }
                if (found.isEmpty()) return none();
                doors.add(found);
                return null;
            }
            case PAIRS: {
                if (pairs.isEmpty()) return none();
                over = new OverlandRoute(surface, pairs.get(0).out.spot, pairs.get(0).in.spot);
                phase = Phase.OVER;
                return null;
            }
            default: {
                Status s = over.step(slice);
                if (s != Status.DONE) return s;
                Pair p = pairs.remove(0);
                Route r = over.route();
                over = null;
                if (r == null) {
                    phase = Phase.PAIRS;
                    return null;
                }
                onGround(r);
                if (p.out.leg != null) legs.add(p.out.leg);
                if (r.length > 0 || p.out.leg == null && p.in.leg == null) legs.add(new Leg(r, null));
                if (p.in.leg != null) legs.add(p.in.leg);
                gap = p.in.gap;
                return Status.DONE;
            }
        }
    }

    /** The next radius; false when there is none. Without a survey the first is all: a wider analysis is big and slow. */
    private boolean wider() {
        if (surveys == null || surveys.forWorld(worldName) == null) return false;
        return ++ring < MOUTH_RADIUS.length && MOUTH_RADIUS[ring] <= surveys.maxRadius();
    }

    private void start() {
        doors.clear();
        ring = 0;
        boolean near = Math.abs(ends[0].x - ends[1].x) <= CAVE_APART && Math.abs(ends[0].z - ends[1].z) <= CAVE_APART;
        phase = under[0] && under[1] && near ? Phase.JOINT : Phase.DOORS;
    }

    /** No way: once more with the ends at the surface in the network, then done with no legs. */
    private Status none() {
        if (again || under[0] && under[1]) return Status.DONE;
        again = true;
        for (int i = 0; i < 2; i++) {
            if (!under[i]) under[i] = strict[i] = true;
        }
        start();
        return null;
    }

    /** The open space around each end, and the heights it was read with. */
    private Heights heights;
    private final FloodFill.Result[] fills = new FloodFill.Result[2];

    /** One grain toward {@link #fills}: a heightmap's section, then the fill itself. True once it's there. */
    private boolean looked(int end) {
        if (fills[end] != null) return true;
        if (heights == null) heights = new Heights(new WorldView(world));
        Pos p = ends[end];
        int size = world.sectionSize(), r = new FloodFill.Options().maxDistance;
        for (int cz = Math.floorDiv(p.z - r, size); cz <= Math.floorDiv(p.z + r, size); cz++)
            for (int cx = Math.floorDiv(p.x - r, size); cx <= Math.floorDiv(p.x + r, size); cx++) {
                if (!heights.ready(cx * size, cz * size)) return false;
            }
        // In half a block (a slab, a snow layer) the player's own cell isn't open; the one above is.
        Pos start = heights.view().isOpen(p.x, p.y, p.z) ? p : p.offset(0, 1, 0);
        fills[end] = FloodFill.fill(heights, start, new FloodFill.Options());
        return false;
    }

    private Status network(Slice slice, Pos a, Pos b, int margin) {
        // A cache of its own: the one the searches share holds the network their site ids are in.
        if (area == null) {
            area = new RouteArea(world, WorldPos.of(worldName, a), null, WorldPos.of(worldName, b), new NetworkSiteSearch.Cache(), params, surveys, margin);
        }
        Status s = area.step(slice);
        if (s == Status.FAILED) failure = area.failure();
        return s;
    }

    /** Terrain above it, and either open space or too deep to be a marker set a little into the ground. */
    private boolean underground(Pos p) {
        int g = surface.ground(p.x, p.z);
        if (g == Heightmap.NONE || g == Heightmap.UNKNOWN || p.y > g) return false;
        return !OverlandRoute.atSurface(g, p.y) || new WorldView(world).isOpen(p.x, p.y, p.z);
    }

    // --- in the network ------------------------------------------------------------------------------------------

    /** The way between two ends in one network, into {@link #legs}; false when they aren't joined. */
    private boolean through(Network net) {
        NodeLocator.Place a = place(net, 0), b = place(net, 1);
        if (a != null && b != null && a.node == b.node && a.edge == b.edge) {
            Route r = within(a, ends[0], ends[1]);
            if (r != null) {
                legs.add(new Leg(r, net));
                return true;
            }
        }
        List<Anchor> from = anchors(net, 0), to = anchors(net, 1);
        Route best = null;
        Anchor bestFrom = null, bestTo = null;
        double bestCost = Double.MAX_VALUE;
        for (Anchor t : to) {
            // The anchors run from the nearest out: a place further from the target only when the nearer ones aren't joined.
            if (best != null && t.gap > bestTo.gap) break;
            Set<String> reach = PathFinder.reachingTo(net, t.node.id, opt);
            for (Anchor f : from) {
                if (best != null && f.gap > bestFrom.gap) break;
                if (!reach.contains(f.node.id)) continue;
                Route r = PathFinder.find(net, f.node.id, t.node.id, opt);
                if (r == null) continue;
                extend(r, f, t);
                if (r.cost >= bestCost) continue;
                best = r;
                bestFrom = f;
                bestTo = t;
                bestCost = r.cost;
            }
        }
        if (best == null) return false;
        gap = bestTo.gap;
        legs.add(new Leg(best, net));
        return true;
    }

    /** Both ends in one place: straight across it, or along the passage. Null when the passage can't be walked that way. */
    private Route within(NodeLocator.Place in, Pos a, Pos b) {
        Route r = new Route();
        r.polyline.add(a);
        if (in.edge != null) {
            int i = nearestPoint(in.edge, a), j = nearestPoint(in.edge, b);
            if (i != j && Double.isInfinite(PathFinder.cost(in.edge, i < j, opt))) return null;
            for (int k = i; k != j; k += i < j ? 1 : -1) if (k != i) r.polyline.add(in.edge.polyline.get(k));
            r.provisional = in.edge.provisional;
        } else {
            r.nodes.add(in.node.id);
            r.steps.add(new Route.Step(in.node.id, null, -1, -1));
            r.provisional = in.node.provisional;
        }
        r.polyline.add(b);
        measure(r);
        return r;
    }

    /** The cave mouths an end is joined to, the cheapest toward the other end first; at most {@link #KEEP}. */
    private List<Door> mouths(Network net, int end) {
        Pos other = ends[1 - end];
        List<Door> out = new ArrayList<>();
        int reached = Integer.MAX_VALUE;
        goesOn = false;
        int edge = MOUTH_RADIUS[ring] - EDGE;
        for (Anchor a : anchors(net, end)) {
            if (a.gap > reached) break;
            Set<String> reach = end == 0 ? PathFinder.reachableFrom(net, a.node.id, opt) : PathFinder.reachingTo(net, a.node.id, opt);
            for (String id : reach) {
                Node n = net.node(id);
                if (n.provisional || Math.abs(n.pos.x - ends[end].x) >= edge || Math.abs(n.pos.z - ends[end].z) >= edge) goesOn = true;
            }
            List<Node> open = new ArrayList<>();
            for (Node n : net.nodes()) if (reach.contains(n.id) && opens(net, n, reach)) open.add(n);
            // By the least each could cost, so the search stops once no other can be among the best.
            Collections.sort(open, (n, o) -> {
                int c = Double.compare(least(a.node, n, other), least(a.node, o, other));
                return c != 0 ? c : n.id.compareTo(o.id);
            });
            for (Node n : open) {
                if (out.size() >= KEEP && least(a.node, n, other) >= total(out.get(KEEP - 1), other)) break;
                Route r = end == 0 ? PathFinder.find(net, a.node.id, n.id, opt) : PathFinder.find(net, n.id, a.node.id, opt);
                if (r == null) continue;
                extend(r, end == 0 ? a : null, end == 1 ? a : null);
                out.add(new Door(new Leg(r, net), RouteShape.spot(n), r.cost, a.gap));
                out.sort((d, e) -> Double.compare(total(d, other), total(e, other)));
                if (out.size() > KEEP) out.remove(KEEP);
                reached = a.gap;
            }
        }
        return out;
    }

    /** Open to the sky: the spot outside a cave mouth, or the mouth itself when it has none that can be reached. */
    private static boolean opens(Network net, Node n, Set<String> reach) {
        if (n.type == NodeType.SURFACE) return true;
        if (n.type != NodeType.ENTRANCE) return false;
        for (Edge e : net.edgesAt(n.id)) {
            Node o = net.node(e.other(n.id));
            if (o != null && o.type == NodeType.SURFACE && reach.contains(o.id)) return false;
        }
        return true;
    }

    private static double least(Node from, Node mouth, Pos other) {
        return Math.sqrt((double) from.pos.dist2(mouth.pos)) + flat(RouteShape.spot(mouth), other);
    }

    private static double total(Door d, Pos other) {
        return d.cost + flat(d.spot, other);
    }

    private void pair() {
        pairs = new ArrayList<>();
        for (Door o : doors.get(0)) for (Door i : doors.get(1)) pairs.add(new Pair(o, i));
        pairs.sort((a, b) -> Double.compare(a.cost, b.cost));
        if (pairs.size() > TRIES) pairs.subList(TRIES, pairs.size()).clear();
    }

    private NodeLocator.Place place(Network net, int end) {
        FloodFill.Result fill = fills[end];
        Pos p = fill.start;
        return fill.size() == 0 ? null : NodeLocator.at(net, p, fill, heights.outside(p.x, p.y, p.z));
    }

    /** The nodes an end can be walked from (or to), the ones in no rock first, then by how far off they are. */
    private List<Anchor> anchors(Network net, int end) {
        Pos p = ends[end];
        List<Anchor> out = new ArrayList<>();
        NodeLocator.Place in = place(net, end);
        if (in != null && in.node != null) {
            out.add(new Anchor(in.node, List.of(), 0));
            return out;
        }
        if (in != null) {
            Edge e = in.edge;
            int i = nearestPoint(e, p);
            // From the passage to either end of it, where it can be walked that way (for the target, the other way).
            if (!Double.isInfinite(PathFinder.cost(e, end == 0, opt))) {
                out.add(new Anchor(net.node(e.to), new ArrayList<>(e.polyline.subList(i, e.polyline.size())), 0));
            }
            if (!Double.isInfinite(PathFinder.cost(e, end == 1, opt))) {
                List<Pos> back = new ArrayList<>(e.polyline.subList(0, i + 1));
                Collections.reverse(back);
                out.add(new Anchor(net.node(e.from), back, 0));
            }
            return out;
        }
        if (strict[end]) {
            for (Node n : net.nodes()) {
                if ((n.type == NodeType.SURFACE || n.type == NodeType.ENTRANCE) && RouteShape.spot(n).dist2(p) <= AT_MOUTH * AT_MOUTH) {
                    out.add(new Anchor(n, List.of(), 0));
                }
            }
            out.sort((a, b) -> Long.compare(a.node.pos.dist2(p), b.node.pos.dist2(p)));
            return out;
        }
        // In no place of the survey's: the places its open space leads into, else (in rock, or not loaded) the nearest.
        FloodFill.Result fill = fills[end];
        int reach = end == 0 ? START_REACH : TARGET_REACH;
        Set<String> seen = new HashSet<>();
        for (Node n : net.nodes()) {
            Pos s = RouteShape.spot(n);
            if (fill.contains(s.x, s.y, s.z) || fill.contains(n.pos.x, n.pos.y, n.pos.z)) {
                out.add(new Anchor(n, List.of(), 0));
                seen.add(n.id);
            }
        }
        for (Node n : net.nodes()) {
            if (seen.contains(n.id) || n.type == NodeType.SURFACE) continue;
            int d = Math.max(1, (int) Math.round(Math.sqrt(offBounds2(n, p))));
            if (d <= reach) out.add(new Anchor(n, List.of(), d));
        }
        out.sort((a, b) -> {
            int c = Integer.compare(a.gap, b.gap);
            if (c == 0) c = Long.compare(a.node.pos.dist2(p), b.node.pos.dist2(p));
            return c != 0 ? c : a.node.id.compareTo(b.node.id);
        });
        return out;
    }

    /** How far a position is from a node: from its bounds (an ore in a big chamber's wall is beside it), squared. */
    private static double offBounds2(Node n, Pos p) {
        if (n.bounds.isEmpty()) return n.pos.dist2(p);
        long dx = Math.max(0, Math.max(n.bounds.minX - p.x, p.x - n.bounds.maxX));
        long dy = Math.max(0, Math.max(n.bounds.minY - p.y, p.y - n.bounds.maxY));
        long dz = Math.max(0, Math.max(n.bounds.minZ - p.z, p.z - n.bounds.maxZ));
        return dx * dx + dy * dy + dz * dz;
    }

    private static int nearestPoint(Edge e, Pos p) {
        int best = 0;
        for (int i = 1; i < e.polyline.size(); i++) {
            if (e.polyline.get(i).dist2(p) < e.polyline.get(best).dist2(p)) best = i;
        }
        return best;
    }

    /** Adds the way from the start to its node, and from the last node to the target, to a route between the nodes. */
    private void extend(Route r, Anchor from, Anchor to) {
        if (from != null) {
            List<Pos> pts = new ArrayList<>();
            pts.add(ends[0]);
            pts.addAll(from.walk);
            if (pts.get(pts.size() - 1).equals(r.polyline.get(0))) pts.remove(pts.size() - 1);
            r.polyline.addAll(0, pts);
        }
        if (to != null) {
            List<Pos> pts = new ArrayList<>(to.walk);
            Collections.reverse(pts);
            if (!pts.isEmpty() && pts.get(0).equals(r.polyline.get(r.polyline.size() - 1))) pts.remove(0);
            r.polyline.addAll(pts);
            // A target in rock: the way ends beside it, never in it.
            if (to.gap == 0 && !ends[1].equals(r.polyline.get(r.polyline.size() - 1))) r.polyline.add(ends[1]);
        }
        measure(r);
    }

    /** Ups and downs smaller than this are the line's own wobble, not the floor's. */
    static final int WOBBLE = 3;

    /**
     * Length, climb, drop and cost from the line itself. The network's own count only its passages, and crossing a
     * chamber as nothing: in a cave of long chambers a 40-block walk came out as 5 paces (2026-12-04).
     */
    private void measure(Route r) {
        double len = 0;
        int climb = 0, drop = 0, y = r.polyline.get(0).y;
        for (int k = 1; k < r.polyline.size(); k++) {
            Pos q = r.polyline.get(k);
            len += Math.sqrt((double) r.polyline.get(k - 1).dist2(q));
            int dy = q.y - y;
            if (Math.abs(dy) < WOBBLE && k < r.polyline.size() - 1) continue;
            if (dy > 0) climb += dy;
            else drop -= dy;
            y = q.y;
        }
        r.length = (int) Math.round(len);
        r.climb = climb;
        r.drop = drop;
        r.cost = len + opt.climbCost * climb + opt.dropCost * drop + opt.swimCost * r.swimLength;
    }

    /** The overland planner's points stand at their 8-block cell's height: each on its own column's ground instead. */
    private void onGround(Route r) {
        for (int i = 1; i < r.polyline.size() - 1; i++) {
            Pos p = r.polyline.get(i);
            int g = surface.ground(p.x, p.z);
            if (g != Heightmap.NONE && g != Heightmap.UNKNOWN) r.polyline.set(i, new Pos(p.x, g + 1, p.z));
        }
    }

    private static double flat(Pos a, Pos b) {
        double dx = a.x - b.x, dz = a.z - b.z;
        return Math.sqrt(dx * dx + dz * dz);
    }
}
