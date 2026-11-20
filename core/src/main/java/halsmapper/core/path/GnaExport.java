package halsmapper.core.path;

import halsmapper.core.geom.Compass;
import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;
import halsmapper.core.network.Edge;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The network as a GameNetworkAnalysis SpaceGraph (design V1.1 §6): {@code space_id}, {@code nodes},
 * {@code edges}, {@code rotation} and {@code provenance}, as GameNetworkAnalysis's design describes it.
 * Core writes the text; the adapter writes the file.
 *
 * <p>Coordinates: SpaceGraph's z is up, so a position goes out as [x, north, up] = [x, -z, y], which keeps
 * the axes right-handed and the compass true (north is -z in the game). {@code level} is the y band, y divided
 * by {@code levelHeight} (rounded down). Hal's Mapper's own type, kind and flags go in {@code tags}.
 */
public final class GnaExport {
    private GnaExport() {}

    public static final String TOOL_VERSION = "1";

    /** The SpaceGraph object (plain maps and lists, ready for {@link Json#write}). */
    public static Map<String, Object> toSpaceGraph(Network net, String spaceId, int levelHeight) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("space_id", spaceId);
        List<Object> nodes = new ArrayList<>();
        for (Node n : net.nodes()) nodes.add(node(n, levelHeight));
        g.put("nodes", nodes);
        List<Object> edges = new ArrayList<>();
        for (Edge e : net.edges()) edges.add(edge(net, e));
        g.put("edges", edges);
        Map<String, Object> rotation = new LinkedHashMap<>();
        for (Node n : net.nodes()) rotation.put(n.id, rotation(net, n));
        g.put("rotation", rotation);
        Map<String, Object> prov = new LinkedHashMap<>();
        Map<String, Object> hm = new LinkedHashMap<>();
        hm.put("source", "halsmapper");
        hm.put("extractor", "halsmapper.network");
        hm.put("params", new LinkedHashMap<String, Object>());
        hm.put("tool_version", TOOL_VERSION);
        prov.put("hm", hm);
        g.put("provenance", prov);
        return g;
    }

    /** The SpaceGraph as indented JSON text. */
    public static String write(Network net, String spaceId, int levelHeight) {
        return Json.pretty(toSpaceGraph(net, spaceId, levelHeight));
    }

    private static List<Object> xyz(Pos p) {
        List<Object> a = new ArrayList<>();
        a.add((long) p.x);
        a.add((long) -p.z);
        a.add((long) p.y);
        return a;
    }

    /** SpaceGraph's node kinds: junction|room|dead_end|entrance|portal|ramp_end|poi. */
    static String kind(NodeType t) {
        switch (t) {
            case JUNCTION: return "junction";
            case DEAD_END: return "dead_end";
            case ENTRANCE: return "entrance";
            case SURFACE: return "poi";
            default: return "room";
        }
    }

    static String sizeClass(Node n) {
        int area = n.floorArea;
        if (area == 0 && n.radius > 0) area = 3 * n.radius * n.radius;
        if (area < 30) return "small";
        if (area < 150) return "medium";
        if (area < 600) return "large";
        return "huge";
    }

    private static Map<String, Object> node(Node n, int levelHeight) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", n.id);
        m.put("kind", kind(n.type));
        m.put("pos", xyz(n.pos));
        m.put("level", (long) Math.floorDiv(n.pos.y, levelHeight));
        if (n.type == NodeType.CHAMBER || n.type == NodeType.ROOM || n.type == NodeType.RAVINE) m.put("size_class", sizeClass(n));
        Map<String, Object> tags = new LinkedHashMap<>();
        tags.put("hm_type", n.type.id());
        if (n.hall) tags.put("hall", Boolean.TRUE);
        if (n.provisional) tags.put("provisional", Boolean.TRUE);
        if (n.depth != 0) tags.put("depth", (long) n.depth);
        if (n.radius != 0) tags.put("radius", (long) n.radius);
        m.put("tags", tags);
        m.put("provenance", "hm");
        return m;
    }

    static String widthClass(Edge e) {
        if (e.widthMean < 3) return "narrow";
        if (e.widthMean < 8) return "wide";
        return "cavern";
    }

    private static Map<String, Object> edge(Network net, Edge e) {
        List<Pos> pts = PathFinder.leg(net, e, true);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.id);
        m.put("a", e.from);
        m.put("b", e.to);
        m.put("length", (double) e.length);
        m.put("turning", turning(pts));
        m.put("dz", (double) (net.node(e.to).pos.y - net.node(e.from).pos.y));
        m.put("width_class", widthClass(e));
        List<Object> poly = new ArrayList<>();
        for (Pos p : pts) poly.add(xyz(p));
        m.put("polyline", poly);
        m.put("one_way", e.kind.oneWay());
        Map<String, Object> tags = new LinkedHashMap<>();
        tags.put("hm_kind", e.kind.id());
        if (e.climb != 0) tags.put("climb", (long) e.climb);
        if (e.drop != 0) tags.put("drop", (long) e.drop);
        if (e.wet) tags.put("wet", Boolean.TRUE);
        if (e.hazard) tags.put("hazard", Boolean.TRUE);
        if (e.provisional) tags.put("provisional", Boolean.TRUE);
        m.put("tags", tags);
        m.put("provenance", "hm");
        return m;
    }

    /** Cumulative horizontal turning along a polyline, in radians, rounded to 3 places. */
    public static double turning(List<Pos> pts) {
        double total = 0;
        int prev = -1;
        for (int i = 1; i < pts.size(); i++) {
            Pos a = pts.get(i - 1), b = pts.get(i);
            if (a.x == b.x && a.z == b.z) continue;
            int h = Compass.heading(b.x - a.x, b.z - a.z);
            if (prev >= 0) total += Math.abs(Compass.turn(prev, h));
            prev = h;
        }
        return Math.round(Math.toRadians(total) * 1000) / 1000.0;
    }

    /** Edges at a node in clockwise order of the heading they leave it by, from north; ties by id. */
    static List<Object> rotation(Network net, Node n) {
        List<Edge> es = net.edgesAt(n.id);
        List<int[]> keyed = new ArrayList<>();
        for (int i = 0; i < es.size(); i++) {
            Edge e = es.get(i);
            int h = PathFinder.leaving(PathFinder.leg(net, e, e.from.equals(n.id)));
            keyed.add(new int[] {h, i});
        }
        keyed.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : es.get(a[1]).id.compareTo(es.get(b[1]).id));
        List<Object> out = new ArrayList<>();
        for (int[] k : keyed) out.add(es.get(k[1]).id);
        return out;
    }
}
