package halsmapper.core.directions;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.describe.DescriberConfig;
import halsmapper.core.describe.Fact;
import halsmapper.core.describe.SiteContext;
import halsmapper.core.describe.SiteDescriber;
import halsmapper.core.geom.Compass;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.path.PathFinder;
import halsmapper.core.path.Route;
import halsmapper.core.text.Words;
import halsmapper.core.util.Hash64;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Routes as directions in words (design V1.2 §1): a construction set. Each piece of the route (node, edge,
 * overland leg, the end) becomes a fragment from a template in {@code lang/<language>/directions.json}; the
 * fragments are merged (§1.1: consecutive "continue" join, steps under 4 paces fold into a neighbour), then
 * rendered in one of three styles (§1.5). Riddle wordings are picked by hashing the seed (a hunt's id, or the
 * route), so the same route and seed always give the same text.
 */
public final class PathDescriber {
    /** How to describe. */
    public static final class Options {
        public String style = Directions.DETAILED;
        public String perspective = Directions.FROM_START;
        /** The player's position, for {@link Directions#FROM_HERE}. */
        public Pos here;
        /** Picks riddle wordings; the hunt's id, or anything stable for the route. */
        public String seed = "";
        /** Language key for what's at the end ("The treasure", "The place you seek"). */
        public String whatKey = "directions.what.place";
        /** Region histogram, landmarks: for the site facts named on the way. May be null. */
        public SiteContext ctx;
        /** Overland legs walked before the route's first node (V1.2 §1.7). May be empty. */
        public final List<OverlandLeg> overland = new ArrayList<>();
    }

    private static final int START = 0, NODE = 1, MOVE = 2, VERT = 3, END = 4, OVER = 5;

    /** One piece of the route, before rendering. */
    private static final class Frag {
        final int kind;
        String text;
        /** MOVE: null = continue; otherwise a turn key ("turnLeft"). VERT: the action key ("drop"). */
        String key;
        /** MOVE: "Down", "Up" or null. */
        String slope;
        int dist;
        String nodeId;
        String edgeId;
        Pos pos;
        int routeIndex = -1;
        /** NODE with key "run": how many chambers the folded run passes through (V1.2 §1.1). */
        int count;
        Node node;
        OverlandLeg leg;

        Frag(int kind) {
            this.kind = kind;
        }
    }

    private final Lang lang;
    private final SiteDescriber site;
    private final DescriberConfig cfg;

    public PathDescriber(Lang lang, BlockTable blocks, DescriberConfig cfg) {
        this.lang = lang;
        this.cfg = cfg == null ? DescriberConfig.defaults() : cfg;
        this.site = new SiteDescriber(lang, blocks, this.cfg);
    }

    /** Overland only (no underground part). */
    public Directions describeOverland(List<OverlandLeg> legs, Options o) {
        Options x = o;
        if (x.overland != legs) {
            x.overland.clear();
            x.overland.addAll(legs);
        }
        return describe(null, null, x);
    }

    /** Directions for a route (may be null for overland only), from its start or from the player's position. */
    public Directions describe(Network net, Route route, Options o) {
        SiteContext ctx = o.ctx == null ? new SiteContext() : o.ctx;
        if (ctx.network == null) ctx.network = net;
        List<Frag> frags = new ArrayList<>();
        int from = 0;
        if (route != null && Directions.FROM_HERE.equals(o.perspective) && o.here != null) {
            long best = Long.MAX_VALUE;
            for (int i = 0; i < route.nodes.size(); i++) {
                long d = net.node(route.nodes.get(i)).pos.dist2(o.here);
                if (d < best) {
                    best = d;
                    from = i;
                }
            }
        }
        boolean overland = !o.overland.isEmpty() && from == 0;
        if (overland) {
            for (OverlandLeg leg : o.overland) {
                Frag f = new Frag(OVER);
                f.leg = leg;
                f.dist = leg.length;
                f.pos = leg.from;
                frags.add(f);
            }
        }
        int length = 0;
        if (overland) for (OverlandLeg l : o.overland) length += l.length;
        if (route != null && !route.nodes.isEmpty()) {
            buildRoute(net, route, from, o, ctx, frags);
            for (int i = from; i < route.edges.size(); i++) length += net.edge(route.edges.get(i)).length;
        }
        fold(net, frags);
        merge(frags);
        Directions d = render(frags, o, ctx);
        d.length = length;
        d.style = o.style;
        return d;
    }

    // ---------------------------------------------------------------------------------------------------
    // Fragments
    // ---------------------------------------------------------------------------------------------------

    private void buildRoute(Network net, Route route, int from, Options o, SiteContext ctx, List<Frag> out) {
        Node first = net.node(route.nodes.get(from));
        Frag start = new Frag(START);
        start.node = first;
        start.nodeId = first.id;
        start.pos = first.floor != null ? first.floor : first.pos;
        start.routeIndex = from;
        if (first.type != NodeType.SURFACE) out.add(start);
        for (int e = from; e < route.edges.size(); e++) {
            Edge edge = net.edge(route.edges.get(e));
            boolean forward = !route.reversed.get(e);
            if (e > from) node(net, route, e, o, out);
            edgeFrags(net, edge, forward, e, out);
        }
        Node last = net.node(route.nodes.get(route.nodes.size() - 1));
        Frag end = new Frag(END);
        end.node = last;
        end.nodeId = last.id;
        end.pos = last.floor != null ? last.floor : last.pos;
        end.routeIndex = route.nodes.size() - 1;
        out.add(end);
    }

    /** The node at route index i: a choice of exits, a turn, or (a chamber passed straight through) a checkpoint. */
    private void node(Network net, Route route, int i, Options o, List<Frag> out) {
        Node n = net.node(route.nodes.get(i));
        if (n.type == NodeType.SURFACE) return;
        Route.Step step = route.steps.get(i);
        String arrivalEdge = route.edges.get(i - 1);
        String leaving = route.edges.get(i);
        List<Edge> exits = new ArrayList<>();
        for (Edge x : net.edgesAt(n.id)) {
            if (!x.id.equals(arrivalEdge)) exits.add(x);
        }
        String turn = turnKey(step.arrivalHeading, step.leavingHeading);
        boolean choice = exits.size() >= 2;
        boolean landmarkNode = n.type == NodeType.CHAMBER || n.type == NodeType.ROOM || n.type == NodeType.RAVINE;
        if (!choice && (turn == null || "straight".equals(turn)) && (!landmarkNode || Directions.TERSE.equals(o.style))) return;
        Frag f = new Frag(NODE);
        f.node = n;
        f.nodeId = n.id;
        f.edgeId = leaving;
        f.pos = n.floor != null ? n.floor : n.pos;
        f.routeIndex = i;
        f.key = choice ? exitText(net, n, exits, net.edge(leaving), step.arrivalHeading, o.style) : null;
        f.slope = turn;
        out.add(f);
    }

    private void edgeFrags(Network net, Edge edge, boolean forward, int routeIndex, List<Frag> out) {
        switch (edge.kind) {
            case SURFACE:
                return;
            case DROP:
                out.add(vert("drop", edge, 0, routeIndex));
                return;
            case CLIMB:
                out.add(vert(forward ? "climb" : "drop", edge, 0, routeIndex));
                return;
            case DOOR:
                out.add(vert("door", edge, 0, routeIndex));
                return;
            case SWIM:
                out.add(vert("swim", edge, edge.length, routeIndex));
                return;
            case CRAWL: {
                Frag f = new Frag(MOVE);
                f.key = "crawl";
                f.dist = edge.length;
                f.edgeId = edge.id;
                f.routeIndex = routeIndex;
                out.add(f);
                return;
            }
            default:
                break;
        }
        List<Pos> pts = PathFinder.leg(net, edge, forward);
        if (pts.size() < 2) return;
        // Falls inside the edge (playtest 2026-11-16: "go down the slope" for a 9-block drop): the leg is cut at each,
        // and the fall said as its own step, "drop down 9 blocks".
        java.util.TreeMap<Integer, Integer> falls = new java.util.TreeMap<>();
        {
            List<Pos> fallAt = forward ? edge.dropAt : edge.backDropAt;
            List<Integer> fallBy = forward ? edge.dropBy : edge.backDropBy;
            for (int k = 0; k < fallAt.size(); k++) {
                Pos at = fallAt.get(k);
                int best = 1;
                long bd = Long.MAX_VALUE;
                for (int j = 1; j < pts.size(); j++) {
                    long d = pts.get(j).dist2(at);
                    if (d < bd) {
                        bd = d;
                        best = j;
                    }
                }
                falls.merge(best, fallBy.get(k), Math::max);
            }
        }
        if (!falls.isEmpty()) {
            int from = 0;
            for (java.util.Map.Entry<Integer, Integer> fall : falls.entrySet()) {
                int to = Math.max(from + 1, fall.getKey());
                if (to - from >= 1) edgeLeg(pts.subList(from, to + 1 > pts.size() ? pts.size() : to + 1), edge, routeIndex, out);
                out.add(vert("dropBy", edge, fall.getValue(), routeIndex));
                from = Math.min(to, pts.size() - 1);
            }
            if (from < pts.size() - 1) edgeLeg(pts.subList(from, pts.size()), edge, routeIndex, out);
            return;
        }
        edgeLeg(pts, edge, routeIndex, out);
    }

    /** Moves along one stretch of a leg: a step at each bend over 45 degrees or change of slope. */
    private void edgeLeg(List<Pos> pts, Edge edge, int routeIndex, List<Frag> out) {
        if (pts.size() < 2) return;
        int segStart = 0;
        int h0 = heading(pts.get(0), pts.get(1));
        String cls0 = slopeClass(pts.get(0), pts.get(1));
        String turn = null;
        for (int j = 2; j < pts.size(); j++) {
            int hj = heading(pts.get(j - 1), pts.get(j));
            String cj = slopeClass(pts.get(j - 1), pts.get(j));
            boolean bend = h0 >= 0 && hj >= 0 && Math.abs(Compass.turn(h0, hj)) > 45;
            if (bend || !cj.equals(cls0)) {
                out.add(move(pts, segStart, j - 1, turn, edge, routeIndex));
                turn = bend ? turnKey(h0, hj) : null;
                segStart = j - 1;
                h0 = hj;
                cls0 = cj;
            }
        }
        out.add(move(pts, segStart, pts.size() - 1, turn, edge, routeIndex));
    }

    private Frag vert(String key, Edge e, int dist, int routeIndex) {
        Frag f = new Frag(VERT);
        f.key = key;
        f.dist = dist;
        f.edgeId = e.id;
        f.routeIndex = routeIndex;
        return f;
    }

    private Frag move(List<Pos> pts, int a, int b, String turn, Edge e, int routeIndex) {
        Frag f = new Frag(MOVE);
        int d = 0;
        for (int k = a + 1; k <= b; k++) d += pts.get(k - 1).distance(pts.get(k));
        int dy = pts.get(b).y - pts.get(a).y;
        f.dist = d;
        f.key = turn;
        f.slope = dy <= -4 ? "Down" : dy >= 4 ? "Up" : null;
        int flat = 0;
        for (int k = a + 1; k <= b; k++) flat += OverlandPlanner.flat(pts.get(k - 1), pts.get(k));
        if (dy >= 2 && dy > flat) {
            Frag v = vert("climbUp", e, 0, routeIndex);
            v.pos = pts.get(a);
            return v;
        }
        f.edgeId = e.id;
        f.pos = pts.get(a);
        f.routeIndex = routeIndex;
        return f;
    }

    private static int heading(Pos a, Pos b) {
        if (a.x == b.x && a.z == b.z) return -1;
        return Compass.heading(b.x - a.x, b.z - a.z);
    }

    private static String slopeClass(Pos a, Pos b) {
        int dy = b.y - a.y;
        return dy <= -2 ? "down" : dy >= 2 ? "up" : "level";
    }

    /** V1.2 §1.2. Null when either heading is unknown. */
    static String turnKey(int arrival, int leaving) {
        if (arrival < 0 || leaving < 0) return null;
        int t = Compass.turn(arrival, leaving);
        int a = Math.abs(t);
        if (a < 30) return "straight";
        if (a < 60) return t > 0 ? "bearRight" : "bearLeft";
        if (a <= 135) return t > 0 ? "turnRight" : "turnLeft";
        return "back";
    }

    // ---------------------------------------------------------------------------------------------------
    // Exit choice (V1.2 §1.3)
    // ---------------------------------------------------------------------------------------------------

    private String exitText(Network net, Node n, List<Edge> exits, Edge chosen, int arrival, String style) {
        boolean riddle = Directions.RIDDLE.equals(style);
        String edgeNoun = riddle ? null : lang.get("site.edge." + chosen.kind.id());
        if (!riddle && chosen.kind == EdgeKind.OPENING && n.type == NodeType.CHAMBER) {
            // Between chambers an opening is a gap, not a doorway (V1.2 §1.3, 2026-11-12).
            edgeNoun = lang.get(chosen.widthMin >= 4 ? "site.edge.gapWide" : "site.edge.gap");
        }
        String mark = uniqueLining(exits, chosen);
        if (mark != null) {
            return riddle ? lang.get("directions.riddle.exit.landmark", "block", site.blockName(mark))
                : lang.get("directions.exit.landmark", "edge", edgeNoun, "block", site.blockName(mark));
        }
        int chosenHeading = leavingHeading(net, n, chosen);
        String dir = chosenHeading < 0 ? null : lang.get("dir." + Compass.POINTS[Compass.point(chosenHeading)]);
        if (arrival < 0 || chosenHeading < 0) {
            if (dir != null) return lang.get("directions.exit.compass", "dir", dir, "edge", edgeNoun == null ? lang.get("site.edge.tunnel") : edgeNoun);
            return lang.get("directions.turn.continue");
        }
        int rel = Compass.turn(arrival, chosenHeading);
        boolean aloneAhead = Math.abs(rel) < 30;
        int same = 0;
        for (Edge x : exits) {
            if (x == chosen) continue;
            int hx = leavingHeading(net, n, x);
            if (hx < 0) continue;
            int rx = Compass.turn(arrival, hx);
            if (Math.abs(rx) < 30) aloneAhead = false;
            boolean sameSide = (rx > 0) == (rel > 0) && rx != 0;
            if (sameSide && (Math.abs(rx) < Math.abs(rel) || (Math.abs(rx) == Math.abs(rel) && x.id.compareTo(chosen.id) < 0))) same++;
        }
        if (aloneAhead) {
            return riddle ? lang.get("directions.riddle.exit.ahead") : lang.get("directions.exit.ahead", "edge", edgeNoun);
        }
        String side = lang.get(rel > 0 ? "directions.side.right" : "directions.side.left");
        String ord = lang.get("directions.ord." + Math.min(same + 1, 6));
        if (riddle) return lang.get("directions.riddle.exit.side", "ord", ord, "side", side);
        if (Directions.DETAILED.equals(style) && dir != null) {
            return lang.get("directions.exit.sideCompass", "ord", ord, "edge", edgeNoun, "side", side, "dir", dir);
        }
        return lang.get("directions.exit.side", "ord", ord, "edge", edgeNoun, "side", side);
    }

    private static int leavingHeading(Network net, Node n, Edge e) {
        return PathFinder.leaving(PathFinder.leg(net, e, e.from.equals(n.id)));
    }

    /**
     * The chosen exit's most-lined wall block that no other exit is lined with too (V1.2 §1.3, by landmark): a
     * key counts for an exit from {@code distinctMinCells} cells, so a stray block at a mouth doesn't share it.
     */
    private String uniqueLining(List<Edge> exits, Edge chosen) {
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> e : chosen.boundary.entrySet()) {
            if (e.getValue() < cfg.distinctMinCells) continue;
            boolean shared = false;
            for (Edge x : exits) {
                Integer other = x == chosen ? null : x.boundary.get(e.getKey());
                if (other != null && other >= cfg.distinctMinCells) {
                    shared = true;
                    break;
                }
            }
            if (shared) continue;
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        return best;
    }

    // ---------------------------------------------------------------------------------------------------
    // Merging (V1.2 §1.1)
    // ---------------------------------------------------------------------------------------------------

    /** A chamber passed straight through, with no choice of exits: a candidate for a folded run. */
    private static boolean through(Frag f) {
        return f.kind == NODE && f.key == null && (f.slope == null || "straight".equals(f.slope)) && f.node != null
            && f.node.type == NodeType.CHAMBER;
    }

    /**
     * V1.2 §1.1 (2026-11-14): a run of chambers joined by openings, with no choice to make, folds into one step,
     * "go on through three long chambers, one opening into the next", ending on the last chamber's check line.
     * Hytale's overlapping caverns come out as chains of halls (V1.1 §2.2's merge ceiling).
     */
    private static void fold(Network net, List<Frag> frags) {
        if (net == null) return;
        for (int i = 0; i < frags.size(); i++) {
            if (!through(frags.get(i))) continue;
            int last = i, count = 1, dist = 0;
            int j = i + 1;
            while (true) {
                int k = j, gap = 0;
                boolean opening = true;
                while (k < frags.size() && (frags.get(k).kind == MOVE || frags.get(k).kind == VERT)) {
                    Frag m = frags.get(k);
                    Edge e = m.edgeId == null ? null : net.edge(m.edgeId);
                    if (m.kind != MOVE || e == null || e.kind != EdgeKind.OPENING) opening = false;
                    gap += m.dist;
                    k++;
                }
                if (!opening || k >= frags.size() || !through(frags.get(k))) break;
                count++;
                dist += gap;
                last = k;
                j = k + 1;
            }
            if (count < 2) continue;
            Frag run = frags.get(last);
            run.key = "run";
            run.count = count;
            run.dist = dist;
            for (int k = last - 1; k >= i; k--) frags.remove(k);
        }
    }

    private static void merge(List<Frag> frags) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = 0; i + 1 < frags.size(); i++) {
                Frag a = frags.get(i), b = frags.get(i + 1);
                if (a.kind == MOVE && b.kind == MOVE && b.key == null && !"crawl".equals(a.key)
                    && eq(a.slope, b.slope)) {
                    a.dist += b.dist;
                    frags.remove(i + 1);
                    changed = true;
                    break;
                }
            }
            for (int i = 0; i < frags.size() && !changed; i++) {
                Frag f = frags.get(i);
                if (f.kind != MOVE || f.dist >= 4 || "crawl".equals(f.key)) continue;
                Frag prev = i > 0 ? frags.get(i - 1) : null;
                Frag next = i + 1 < frags.size() ? frags.get(i + 1) : null;
                if (prev != null && prev.kind == MOVE) {
                    prev.dist += f.dist;
                } else if (next != null && next.kind == MOVE) {
                    next.dist += f.dist;
                    if (next.key == null) next.key = f.key;
                }
                frags.remove(i);
                changed = true;
            }
        }
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    // ---------------------------------------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------------------------------------

    private Directions render(List<Frag> frags, Options o, SiteContext ctx) {
        Directions d = new Directions();
        boolean riddle = Directions.RIDDLE.equals(o.style);
        int nodes = 0;
        int i = 0;
        int stepNo = 0;
        while (i < frags.size()) {
            Frag f = frags.get(i);
            String text;
            Frag anchor = f;
            switch (f.kind) {
                case OVER:
                    text = overland(f.leg, o, stepNo);
                    break;
                case START:
                    text = start(f.node, o, ctx, stepNo);
                    break;
                case NODE: {
                    nodes++;
                    text = nodeText(f, o, ctx, stepNo);
                    if (riddle && i + 1 < frags.size() && (frags.get(i + 1).kind == MOVE || frags.get(i + 1).kind == VERT)
                        && !(i + 2 < frags.size() && frags.get(i + 2).kind == END)) {
                        text = lang.get("directions.then", "a", text, "b", moveText(frags.get(i + 1), o, stepNo));
                        i++;
                    }
                    break;
                }
                case VERT: {
                    text = moveText(f, o, stepNo);
                    if (i + 1 < frags.size() && frags.get(i + 1).kind == MOVE
                        && !(riddle && i + 2 < frags.size() && frags.get(i + 2).kind == END)) {
                        text = lang.get("directions.then", "a", text, "b", moveText(frags.get(i + 1), o, stepNo));
                        i++;
                    }
                    break;
                }
                case MOVE: {
                    if (riddle && i + 1 < frags.size() && frags.get(i + 1).kind == END) {
                        Frag end = frags.get(i + 1);
                        text = end(end.node, o, ctx, stepNo, f.dist);
                        anchor = end;
                        i++;
                    } else {
                        text = moveText(f, o, stepNo);
                    }
                    break;
                }
                case END:
                default:
                    text = end(f.node, o, ctx, stepNo, -1);
                    break;
            }
            Pos pos = anchor.pos != null ? anchor.pos : f.pos;
            d.steps.add(new Directions.Step(lang.get("directions.sentence", "x", Lang.capitalize(text)),
                anchor.nodeId != null ? anchor.nodeId : f.nodeId, anchor.edgeId != null ? anchor.edgeId : f.edgeId, pos,
                f.kind == OVER ? -1 : (anchor.routeIndex >= 0 ? anchor.routeIndex : f.routeIndex)));
            stepNo++;
            i++;
        }
        if (riddle) {
            d.summary = lang.get("directions.sentence", "x", lang.get("directions.summary.riddle", "n", nodes + 1));
        } else {
            int total = 0;
            for (Frag f : frags) total += f.dist;
            d.summary = lang.get("directions.sentence", "x", lang.get("directions.summary", "n", d.steps.size(), "dist", Words.paces(lang, total)));
        }
        return d;
    }

    private String dist(int paces, Options o, boolean overland) {
        if (Directions.RIDDLE.equals(o.style)) {
            if (overland && paces > 200) return lang.get("directions.overland.dist.fair");
            return lang.get(paces < 20 ? "directions.riddle.dist.near" : paces < 60 ? "directions.riddle.dist.mid" : "directions.riddle.dist.far");
        }
        if (overland && paces > 200 && Directions.TERSE.equals(o.style)) {
            return lang.get(paces > 400 ? "directions.overland.dist.long" : "directions.overland.dist.fair");
        }
        return Words.paces(lang, paces);
    }

    /** A riddle template by kind, picked by hashing the seed and the step number; null when the files have none. */
    private String riddle(String kind, Options o, int stepNo, Object... args) {
        int count = 0;
        while (lang.has("directions.riddle." + kind + "." + (count + 1))) count++;
        if (count == 0) return null;
        int pick = (Hash64.of(o.seed + "|" + stepNo + "|" + kind) & 0x7fffffff) % count;
        return lang.get("directions.riddle." + kind + "." + (pick + 1), args);
    }

    /** "the wide chamber with a pool of water" (facts: 0 for terse, 1 on the way, 2 at the end). */
    private String place(Node n, SiteContext ctx, int facts) {
        String body = site.nounPhrase(n, false);
        if (facts <= 0) return "the " + body;
        List<Fact> fs = site.facts(n, ctx);
        if (fs.isEmpty()) return "the " + body;
        String list = fs.size() == 1 || facts == 1 ? site.phrase(fs.get(0))
            : lang.get("site.and2", "a", site.phrase(fs.get(0)), "b", site.phrase(fs.get(1)));
        return "the " + body + lang.get("site.with", "facts", list);
    }

    private String start(Node n, Options o, SiteContext ctx, int stepNo) {
        boolean entrance = n.type == NodeType.ENTRANCE;
        String place = place(n, ctx, Directions.TERSE.equals(o.style) ? 0 : 1);
        if (Directions.RIDDLE.equals(o.style)) {
            String r = riddle(entrance ? "start.entrance" : "start", o, stepNo, "place", place);
            if (r != null) return r;
        }
        return lang.get(entrance ? "directions.start.entrance" : "directions.start", "place", place);
    }

    private String nodeText(Frag f, Options o, SiteContext ctx, int stepNo) {
        String place = place(f.node, ctx, Directions.TERSE.equals(o.style) ? 0 : 1);
        if ("run".equals(f.key)) {
            String n = lang.has("directions.count." + f.count) ? lang.get("directions.count." + f.count) : String.valueOf(f.count);
            return lang.get(Directions.RIDDLE.equals(o.style) ? "directions.riddle.run" : "directions.node.run", "n", n, "place", place);
        }
        if (f.key == null) {
            boolean straight = f.slope == null || "straight".equals(f.slope);
            if (straight) {
                if (Directions.RIDDLE.equals(o.style)) {
                    String r = riddle("through", o, stepNo, "place", place);
                    if (r != null) return r;
                }
                return lang.get("directions.node.through", "place", place);
            }
            String turn = lang.get("directions.turn." + f.slope);
            boolean in = f.node.type == NodeType.CHAMBER || f.node.type == NodeType.ROOM || f.node.type == NodeType.RAVINE;
            return lang.get(in ? "directions.node.passIn" : "directions.node.pass", "place", place, "turn", turn);
        }
        if (Directions.RIDDLE.equals(o.style)) {
            String r = riddle("node", o, stepNo, "place", place, "exit", f.key);
            if (r != null) return r;
        }
        boolean at = f.node.type == NodeType.JUNCTION || f.node.type == NodeType.DEAD_END || f.node.type == NodeType.ENTRANCE;
        return lang.get(at ? "directions.node.at" : "directions.node", "place", place, "exit", f.key);
    }

    private String moveText(Frag f, Options o, int stepNo) {
        boolean riddle = Directions.RIDDLE.equals(o.style);
        String dist = dist(f.dist, o, false);
        if (f.kind == VERT && "dropBy".equals(f.key)) {
            // A fall is said in blocks, never paces; a riddle says only that it's a long one.
            dist = lang.get(f.dist == 1 ? "directions.blocks.one" : "directions.blocks", "n", f.dist);
            if (riddle) dist = lang.get(f.dist >= 6 ? "directions.riddle.fall.long" : "directions.riddle.fall.short");
        }
        if (f.kind == VERT) {
            if (riddle) {
                String r = riddle("move." + f.key, o, stepNo, "dist", dist);
                if (r != null) return r;
            }
            return lang.get("directions.move." + f.key, "dist", dist);
        }
        if ("crawl".equals(f.key)) {
            if (riddle) {
                String r = riddle("move.crawl", o, stepNo, "dist", dist);
                if (r != null) return r;
            }
            return lang.get("directions.move.crawl", "dist", dist);
        }
        String turn = f.key == null || "straight".equals(f.key) ? null : lang.get("directions.turn." + f.key);
        if (riddle) {
            String r;
            if (turn != null) r = riddle("move.turn", o, stepNo, "turn", turn, "dist", dist);
            else if (f.slope != null) r = riddle("move.slope" + f.slope, o, stepNo, "dist", dist);
            else r = riddle("move", o, stepNo, "dist", dist);
            if (r != null) return r;
        }
        if (turn != null) return lang.get("directions.move.turn", "turn", turn, "dist", dist);
        if (f.slope != null) return lang.get("directions.move.slope" + f.slope, "dist", dist);
        return lang.get("directions.move.continue", "dist", dist);
    }

    /** The end. {@code walked} is the riddle's last move folded in (-1 when there's none). */
    private String end(Node n, Options o, SiteContext ctx, int stepNo, int walked) {
        String what = lang.get(o.whatKey);
        if (Directions.RIDDLE.equals(o.style)) {
            List<Fact> fs = site.facts(n, ctx);
            if (!fs.isEmpty() && walked >= 0) {
                String r = riddle("end", o, stepNo, "dist", dist(walked, o, false), "fact", site.phrase(fs.get(0)), "place", place(n, ctx, 0));
                if (r != null) return r;
            }
            String r = riddle("end.plain", o, stepNo, "place", place(n, ctx, 1));
            if (r != null) return r;
        }
        int facts = Directions.TERSE.equals(o.style) ? 0 : 2;
        return lang.get("directions.end", "what", what, "place", place(n, ctx, facts));
    }

    private String overland(OverlandLeg leg, Options o, int stepNo) {
        boolean riddle = Directions.RIDDLE.equals(o.style);
        String dist = dist(leg.length, o, true);
        String dir = lang.get("dir." + Compass.POINTS[Compass.point(leg.heading)]);
        String primary = null;
        String kind;
        Object[] args;
        switch (leg.feature) {
            case RIVER:
                kind = "river";
                args = new Object[] {"flow", lang.get("directions.overland.river.flow." + (leg.flow == null ? "along" : leg.flow))};
                break;
            case CROSS:
                kind = "cross";
                args = new Object[0];
                break;
            case LAKE: {
                kind = leg.sea ? "sea" : "lake";
                int travel = Compass.heading(leg.to.x - leg.from.x, leg.to.z - leg.from.z);
                // leg.heading points from the lake to the walker; the words name where the lake is (playtest
                // 2026-11-12: "the lake is to the west, not the east").
                int lakeAt = (leg.heading + 180) % 360;
                String side = lang.get(Compass.turn(travel, lakeAt) > 0 ? "directions.side.right" : "directions.side.left");
                args = new Object[] {"dir", lang.get("dir." + Compass.POINTS[Compass.point(lakeAt)]), "side", side};
                break;
            }
            case RIDGE:
                kind = "ridge";
                args = new Object[0];
                break;
            case VALLEY:
                kind = "valley";
                args = new Object[0];
                break;
            case CLIFF:
                kind = "cliff";
                args = new Object[0];
                break;
            case LANDMARK:
                kind = "landmark";
                args = new Object[] {"landmark", landmarkName(leg.landmark)};
                break;
            case BEARING:
            default:
                kind = "bearing";
                args = new Object[] {"dir", dir, "dist", dist};
                break;
        }
        if (riddle) primary = riddle("overland." + kind, o, stepNo, args);
        if (primary == null) {
            primary = lang.get(kind.equals("bearing") && riddle ? "directions.overland.bearingRiddle" : "directions.overland." + kind, args);
        }
        String until = null;
        String prefix = riddle ? "directions.riddle.overland.until." : "directions.overland.until.";
        switch (leg.until) {
            case FOREST_OUT:
                until = lang.get(prefix + "forestOut");
                break;
            case FOREST_IN:
                until = lang.get(prefix + "forestIn");
                break;
            case ZONE:
                until = lang.get(prefix + "zone", "a", zoneName(leg.zoneFrom), "b", zoneName(leg.zoneTo));
                break;
            case CLIFF:
                until = lang.get(prefix + "cliff");
                break;
            default:
                if (leg.feature != OverlandLeg.Feature.BEARING && leg.feature != OverlandLeg.Feature.CROSS
                    && leg.feature != OverlandLeg.Feature.LANDMARK) {
                    until = lang.get("directions.overland.until.dist", "dist", dist);
                }
        }
        return until == null ? primary : lang.get("directions.overland.leg", "primary", primary, "until", until);
    }

    private String landmarkName(String name) {
        if (name != null && name.startsWith("tall:")) {
            return lang.get("directions.overland.landmark.tall", "thing", lang.get("directions.overland.thing." + name.substring(5)));
        }
        return name;
    }

    private String zoneName(String key) {
        if (key == null) return "?";
        String k = "directions.zone." + key;
        return lang.has(k) ? lang.get(k) : SiteDescriber.humanize(key);
    }
}
