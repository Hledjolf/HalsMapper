package halsmapper.core.places;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.network.VoidAnalysis;
import halsmapper.core.path.PathFinder;
import halsmapper.core.path.PathOptions;
import halsmapper.core.path.Route;
import halsmapper.core.rooms.RoomAnalyzer;
import halsmapper.core.rooms.RoomOptions;
import halsmapper.core.survey.AreaJob;
import halsmapper.core.survey.Survey;
import halsmapper.core.survey.Surveys;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code findSites} for the network's kinds (contract §4, design V1.1): chamber, deadEnd, junction, ravine and
 * room, with {@code depth}, {@code fromEntrance}, {@code contains}/{@code excludes}, {@code dry},
 * {@code reachable} and {@code provisional}. Analyzes the chunks within the radius (void analyzer, then the room
 * analyzer), then filters the nodes. The last network per world is kept in a {@link Cache} so site describers
 * can find a node by id.
 */
public final class NetworkSiteSearch implements Searches.SiteSearch {
    /** Site ids of {@code orSurface}'s spots: {@code surface:x,y,z}, the standing cell (HM-D045). */
    public static final String SURFACE_PREFIX = "surface:";

    /**
     * The most recent networks per world, for describers and for re-use: up to {@link #KEEP} each, newest first, so a
     * site from one search can still be described after another search in a different area (2026-11-19: a cave mouth
     * from a caveEntrance search, described after a chamber search had replaced the only cached network, answered
     * none).
     */
    public static final class Cache {
        public static final int KEEP = 4;
        private final Map<String, java.util.ArrayDeque<Network>> byWorld = new HashMap<>();

        /** The newest network for the world, or null. */
        public Network get(String world) {
            java.util.ArrayDeque<Network> d = byWorld.get(world);
            return d == null ? null : d.peekFirst();
        }

        public void put(String world, Network n) {
            java.util.ArrayDeque<Network> d = byWorld.computeIfAbsent(world, w -> new java.util.ArrayDeque<>());
            d.remove(n);
            d.addFirst(n);
            while (d.size() > KEEP) d.removeLast();
        }

        /** A node by id in any cached network, newest first; null when not found (its area changed, or wasn't analyzed). */
        public Node node(String id) {
            if (id == null) return null;
            for (java.util.ArrayDeque<Network> d : byWorld.values()) {
                for (Network n : d) {
                    Node node = n.node(id);
                    if (node != null) return node;
                }
            }
            return null;
        }

        /** The cached network holding a node, newest first; null when none does. */
        public Network networkOf(String id) {
            if (id == null) return null;
            for (java.util.ArrayDeque<Network> d : byWorld.values()) {
                for (Network n : d) {
                    if (n.node(id) != null) return n;
                }
            }
            return null;
        }
    }

    private final NetworkParams params;
    private final RoomOptions roomOptions;
    private final Cache cache;
    private final Surveys surveys;

    public NetworkSiteSearch(NetworkParams params, RoomOptions roomOptions, Cache cache) {
        this(params, roomOptions, cache, null);
    }

    /**
     * With the survey (V1.1 §2.9): the area's graph comes from the survey's records (stitched and cached), and
     * only chunks it hasn't surveyed are analyzed, as a cold search. Without one, the area is analyzed on the spot.
     */
    public NetworkSiteSearch(NetworkParams params, RoomOptions roomOptions, Cache cache, Surveys surveys) {
        this.params = params;
        this.roomOptions = roomOptions;
        this.cache = cache;
        this.surveys = surveys;
    }

    @Override
    public List<String> kinds() {
        return List.of("caveEntrance", "chamber", "deadEnd", "junction", "ravine", "room");
    }

    @Override
    public boolean reachable() {
        return true;
    }

    @Override
    public PlaceJob start(ChunkSource world, WorldPos near, SiteQuery query) {
        return new Job(world, near, query);
    }

    /** The contract's kind for a node: {@code caveEntrance} for entrances, else the node type's id. */
    static String kindOf(Node n) {
        return n.type == NodeType.ENTRANCE ? "caveEntrance" : n.type.id();
    }

    private final class Job implements PlaceJob {
        private final ChunkSource src;
        private final WorldView view;
        private final String world;
        private Pos near;
        private final SiteQuery q;
        private final VoidAnalysis analysis;
        private final Survey survey;
        private final AreaJob surveyed;
        private final int cx0, cz0, cx1, cz1;
        private final Box area;
        private Stepper voids;
        private RoomAnalyzer rooms;
        private Network net;
        private List<Object> result;
        private String failure;

        Job(ChunkSource src, WorldPos near, SiteQuery q) {
            this.src = src;
            this.view = new WorldView(src);
            this.world = near.world;
            this.near = near.pos();
            this.q = q;
            int size = src.sectionSize();
            this.survey = surveys == null ? null : surveys.forWorld(world);
            int reach = survey == null ? q.radius : Math.min(q.radius, surveys.maxRadius());
            cx0 = Math.floorDiv(this.near.x - reach, size);
            cx1 = Math.floorDiv(this.near.x + reach, size);
            cz0 = Math.floorDiv(this.near.z - reach, size);
            cz1 = Math.floorDiv(this.near.z + reach, size);
            if (survey != null) {
                this.analysis = null;
                this.surveyed = new AreaJob(survey, cx0, cz0, cx1, cz1, surveys.noWorkers());
            } else {
                this.surveyed = null;
                this.analysis = new VoidAnalysis(view, world, params);
                analysis.add(cx0, cz0, cx1, cz1, src.minSection(), src.maxSection());
            }
            this.area = new Box(cx0 * size, src.minSection() * size, cz0 * size,
                cx1 * size + size - 1, (src.maxSection() + 1) * size - 1, cz1 * size + size - 1);
        }

        @Override
        public java.util.function.Supplier<Object> computation() {
            if (filterComp != null) {
                java.util.function.Supplier<Object> c = filterComp;
                filterComp = null;
                return c;
            }
            if (rooms != null) return rooms.computation();
            return surveyed == null ? null : surveyed.computation();
        }

        @Override
        public String failure() {
            return failure;
        }

        private volatile String why;

        @Override
        public String why() {
            return why;
        }

        @Override
        public Status step(Slice slice) {
            if (net == null && surveyed != null) {
                Status s = surveyed.step(slice);
                if (s == Status.COMPUTE || s == Status.CONTINUE) return s;
                if (s == Status.FAILED) {
                    failure = surveyed.failure();
                    return Status.FAILED;
                }
                net = surveyed.network();
                // Built rooms are added once to a stitched graph, and kept with it in the survey's cache; only when the
                // query asks for rooms (the room analyzer reads the live world on the world thread).
                if (q.kinds.contains("room") && survey.store.claimRooms(cx0, cz0, cx1, cz1)) {
                    rooms = new RoomAnalyzer(view, world, area, null, net, this::naturalNodeAt, roomOptions);
                }
            }
            if (net == null) {
                if (voids == null) voids = analysis.job();
                if (voids.step(slice) != Status.DONE) return Status.CONTINUE;
                net = analysis.network();
                rooms = new RoomAnalyzer(view, world, area, null, net, this::naturalNodeAt, roomOptions);
            }
            if (rooms != null) {
                Status s = rooms.step(slice);
                if (s == Status.CONTINUE || s == Status.COMPUTE) return s;
                rooms = null;
            }
            if (filtering) {
                result = castList(slice.result());
                return finish();
            }
            cache.put(world, net);
            // A start in the air or inside a hill stands on the ground first (HM-D050), here on the world's thread.
            near = Grounding.ground(near, NetworkRouteSearch.ground(src, world, view, surveys));
            // The filter (and a route per candidate for reachable) is pure over the graph: on a worker when there is
            // one, so a big area's filter doesn't hold the world thread (survey smoke run: 13 ms in one step).
            if (surveyed != null && slice.workersAvailable()) {
                if (!slice.workerRoom()) return Status.CONTINUE;
                filterComp = () -> filter();
                filtering = true;
                return Status.COMPUTE;
            }
            result = filter();
            return finish();
        }

        private volatile int surveyedShare = -1;

        @Override
        public int surveyed() {
            return surveyedShare;
        }

        /**
         * On the world thread, once the caves are filtered (HM-D045): the share of the search circle surveyed, and with
         * {@code orSurface} and nothing found, surface spots from the survey's heights.
         */
        private Status finish() {
            if (survey == null) return Status.DONE;
            int size = src.sectionSize();
            int in = 0, have = 0;
            for (int cx = cx0; cx <= cx1; cx++) {
                for (int cz = cz0; cz <= cz1; cz++) {
                    long mx = (long) cx * size + size / 2 - near.x, mz = (long) cz * size + size / 2 - near.z;
                    if (mx * mx + mz * mz > (long) q.radius * q.radius) continue;
                    in++;
                    if (survey.store.get(cx, cz) != null) have++;
                }
            }
            surveyedShare = in == 0 ? 100 : (int) (100L * have / in);
            if (!q.orSurface || (result != null && !result.isEmpty())) return Status.DONE;
            int[] left = new int[5];
            List<SurfaceSpots.Spot> spots = SurfaceSpots.find(surveyGround(size), near, q.minDistance, q.radius, q.reachable, q.limit, left,
                p -> q.keptAway(world, p));
            List<Object> out = new ArrayList<>();
            for (SurfaceSpots.Spot sp : spots) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pos", WorldPos.of(world, sp.pos).toJson());
                m.put("kind", "surface");
                m.put("site", SURFACE_PREFIX + sp.pos.x + "," + sp.pos.y + "," + sp.pos.z);
                m.put("depth", 0L);
                m.put("distance", (long) sp.distance);
                m.put("provisional", false);
                out.add(m);
            }
            why = (why == null ? "" : why + "; ") + "orSurface: " + out.size() + " surface spots (left out: " + SurfaceSpots.diag(left) + ")";
            result = out;
            return Status.DONE;
        }

        /** The survey's heights and surface water, by column; unknown where a chunk has no clean record. */
        private SurfaceSpots.Ground surveyGround(int size) {
            return new SurfaceSpots.Ground() {
                private halsmapper.core.network.SurveyRecord rec(int x, int z) {
                    int cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size);
                    halsmapper.core.network.SurveyRecord r = survey.store.get(cx, cz);
                    if (r == null || r.surface == null || r.size != size || survey.store.isDirty(cx, cz)) return null;
                    return r;
                }

                @Override
                public int ground(int x, int z) {
                    halsmapper.core.network.SurveyRecord r = rec(x, z);
                    return r == null ? halsmapper.core.world.Heightmap.UNKNOWN : r.heights.groundAt(x, z);
                }

                @Override
                public int top(int x, int z) {
                    halsmapper.core.network.SurveyRecord r = rec(x, z);
                    return r == null ? halsmapper.core.world.Heightmap.UNKNOWN : r.heights.topAt(x, z);
                }

                @Override
                public boolean wet(int x, int z) {
                    halsmapper.core.network.SurveyRecord r = rec(x, z);
                    return r == null || r.surface.fluidAt(Math.floorMod(x, size), Math.floorMod(z, size)) != null;
                }
            };
        }

        private boolean filtering;
        private java.util.function.Supplier<Object> filterComp;

        @SuppressWarnings("unchecked")
        private List<Object> castList(Object o) {
            return (List<Object>) o;
        }

        /** The natural node nearest a cell just outside a building's portal, within 6 blocks. */
        private String naturalNodeAt(Pos p) {
            Node best = null;
            long bestD = 36;
            for (Node n : net.nodes()) {
                if (n.type == NodeType.ROOM) continue;
                long d = n.pos.dist2(p);
                if (d <= bestD && (best == null || d < bestD)) {
                    best = n;
                    bestD = d;
                }
            }
            return best == null ? null : best.id;
        }

        private List<Object> filter() {
            Map<String, Integer> fromEntrance = entranceDistances();
            BlockTable blocks = src.blocks();
            List<Object[]> rows = new ArrayList<>();
            long r2 = (long) q.radius * q.radius;
            // How many candidates each rule left out, for the log line on an empty answer (HM-D045).
            int[] out_ = new int[12];
            int nodes = 0, ofKind = 0;
            for (Node n : net.nodes()) {
                nodes++;
                String kind = kindOf(n);
                if (!q.kinds.contains(kind)) continue;
                ofKind++;
                if (n.provisional && !q.provisional) { out_[0]++; continue; }
                boolean entrance = n.type == NodeType.ENTRANCE;
                Pos spot = entrance ? outside(n) : (n.floor != null ? n.floor : n.pos);
                long d2 = spot.dist2(near);
                if (d2 > r2) { out_[1]++; continue; }
                if (q.minDistance > 0 && d2 < (long) q.minDistance * q.minDistance) { out_[2]++; continue; }
                if (!entrance && q.depthMin != null && n.depth < q.depthMin) { out_[3]++; continue; }
                if (!entrance && q.depthMax != null && n.depth > q.depthMax) { out_[3]++; continue; }
                if (q.fromMin != null || q.fromMax != null) {
                    Integer e = fromEntrance.get(n.id);
                    if (e == null) { out_[4]++; continue; }
                    if (q.fromMin != null && e < q.fromMin) { out_[4]++; continue; }
                    if (q.fromMax != null && e > q.fromMax) { out_[4]++; continue; }
                }
                if (q.dry && !n.fluids.isEmpty()) { out_[5]++; continue; }
                if (q.contains.given && !has(n, q.contains, blocks, true)) { out_[6]++; continue; }
                if (q.excludes.given && has(n, q.excludes, blocks, false)) { out_[6]++; continue; }
                if (q.keptAway(world, spot)) { out_[9]++; continue; }
                int distance = (int) Math.round(Math.sqrt((double) d2));
                if (q.reachable) {
                    // Where the walk starts is chosen as findRoute chooses it (HM-D045: the nearest node within 24
                    // blocks was often in another cave, or there was none, and every candidate was left out): a node
                    // that reaches this one, the player walking overland to a cave mouth when on the surface.
                    PathOptions o = footOptions();
                    String start = PathFinder.snapStart(net, near, n.id, o);
                    if (start == null) { out_[7]++; continue; }
                    Route r = start.equals(n.id) ? null : PathFinder.find(net, start, n.id, o);
                    if (!start.equals(n.id) && (r == null || swims(r))) { out_[8]++; continue; }
                    Node sn = net.node(start);
                    int overland = (int) Math.round(Math.sqrt((double) sn.pos.dist2(near)));
                    distance = overland + (r == null ? 0 : r.length);
                }
                rows.add(new Object[] {distance, n, spot});
            }
            rows.sort((a, b) -> {
                int c = Integer.compare((Integer) a[0], (Integer) b[0]);
                return c != 0 ? c : ((Node) a[1]).id.compareTo(((Node) b[1]).id);
            });
            why = "network " + nodes + " nodes, " + ofKind + " of the kinds asked; left out: "
                + (out_[0] > 0 ? out_[0] + " provisional, " : "")
                + out_[1] + " beyond radius " + q.radius + ", " + out_[2] + " nearer than " + q.minDistance + ", "
                + out_[3] + " by depth, " + out_[4] + " by fromEntrance, " + out_[5] + " wet, "
                + (out_[6] > 0 ? out_[6] + " by contains/excludes, " : "")
                + (out_[9] > 0 ? out_[9] + " in awayFrom, " : "")
                + (q.reachable ? out_[7] + " with no way in on foot, " + out_[8] + " unreachable on foot, " : "")
                + rows.size() + " matched";
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < rows.size() && i < q.limit; i++) {
                Node n = (Node) rows.get(i)[1];
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pos", WorldPos.of(world, (Pos) rows.get(i)[2]).toJson());
                m.put("kind", kindOf(n));
                m.put("site", n.id);
                m.put("depth", n.type == NodeType.ENTRANCE ? 0L : (long) n.depth);
                m.put("distance", (long) (int) (Integer) rows.get(i)[0]);
                m.put("provisional", n.provisional);
                out.add(m);
            }
            return out;
        }

        /** An entrance's spot outside: the floor of its surface stand-in node, else the entrance's own floor. */
        private Pos outside(Node entrance) {
            for (Edge e : net.edgesAt(entrance.id)) {
                Node o = net.node(e.other(entrance.id));
                if (o != null && o.type == NodeType.SURFACE) return o.floor != null ? o.floor : o.pos;
            }
            return entrance.floor != null ? entrance.floor : entrance.pos;
        }

        /** Node expansions one reachability check may take; past it the candidate is skipped. */
        static final int REACH_EXPANSIONS = 20000;

        private PathOptions footOptions() {
            PathOptions o = PathOptions.defaults();
            o.allowHazard = false;
            o.maxFall = 5;
            // Each candidate's reachability check is bounded (QG-048): a wide search gives up on one candidate
            // rather than on the server.
            o.maxExpansions = REACH_EXPANSIONS;
            o.allowProvisional = q.provisional;
            return o;
        }

        private boolean swims(Route r) {
            for (String id : r.edges) {
                Edge e = net.edge(id);
                if (e != null && (e.kind == EdgeKind.SWIM || e.hazard)) return true;
            }
            return false;
        }

        /** Edges from the nearest entrance, by breadth-first search from every entrance at once. */
        private Map<String, Integer> entranceDistances() {
            Map<String, Integer> dist = new HashMap<>();
            ArrayDeque<String> queue = new ArrayDeque<>();
            for (Node n : net.nodes()) {
                if (n.type == NodeType.ENTRANCE) {
                    dist.put(n.id, 0);
                    queue.add(n.id);
                }
            }
            while (!queue.isEmpty()) {
                String id = queue.poll();
                int d = dist.get(id);
                for (Edge e : net.edgesAt(id)) {
                    String o = e.other(id);
                    Node on = net.node(o);
                    if (on == null || on.type == NodeType.SURFACE || dist.containsKey(o)) continue;
                    dist.put(o, d + 1);
                    queue.add(o);
                }
            }
            return dist;
        }

        /** {@code all}: the node has at least one of each list given; otherwise: it has any listed thing. */
        private boolean has(Node n, SiteQuery.Filter f, BlockTable blocks, boolean all) {
            boolean cls = anyClass(n, f.blockClass, blocks), blk = anyBlock(n, f.block), fl = anyFluid(n, f.fluid);
            if (all) {
                return (f.blockClass.isEmpty() || cls) && (f.block.isEmpty() || blk) && (f.fluid.isEmpty() || fl);
            }
            return cls || blk || fl;
        }

        private boolean anyClass(Node n, List<String> classes, BlockTable blocks) {
            if (classes.isEmpty()) return false;
            for (String key : n.exposed.keySet()) {
                BlockInfo b = blocks.byKey(key);
                if (b != null && classes.contains(b.cls.id())) return true;
            }
            for (String key : n.furnishings.keySet()) {
                BlockInfo b = blocks.byKey(key);
                if (b != null && classes.contains(b.cls.id())) return true;
            }
            return false;
        }

        private boolean anyBlock(Node n, List<String> keys) {
            for (String k : keys) {
                if (n.exposed.containsKey(k) || n.furnishings.containsKey(k)) return true;
            }
            return false;
        }

        private boolean anyFluid(Node n, List<String> keys) {
            for (String k : keys) {
                if (n.fluids.containsKey(k)) return true;
            }
            return false;
        }

        @Override
        public Object result() {
            return result;
        }
    }
}
