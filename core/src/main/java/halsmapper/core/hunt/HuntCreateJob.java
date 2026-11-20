package halsmapper.core.hunt;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.describe.SiteContext;
import halsmapper.core.directions.Directions;
import halsmapper.core.directions.OverlandLeg;
import halsmapper.core.directions.OverlandPlanner;
import halsmapper.core.directions.PathDescriber;
import halsmapper.core.directions.SurfaceSource;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.network.Network;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.network.Node;
import halsmapper.core.network.VoidAnalysis;
import halsmapper.core.path.RouteShape;
import halsmapper.core.work.Cost;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Creates a hunt (design V1.2 §2): the network around the start (analyzed, or given), the site and checkpoints
 * ({@link SitePicker}, V1.2 §2.1), the chest (and Medium's mark), the overland legs to the cave mouth, the
 * directions and the note. When it's DONE, {@link #hunt()} is ready for the adapter to place ({@link Hunt#changes})
 * and hand to {@link HuntRunner#start}. FAILED reasons: {@code noSite}, {@code noFloor}.
 *
 * <p>No step runs long on the game thread: picking runs on a worker when there is one (else a candidate per
 * grain); the chest's spot and each mark's check go a layer of cells per grain, every section they read a grain of
 * its own first; the overland plan goes a few grid cells, a surface read or a piece of the route search per grain
 * ({@link OverlandPlanner.Job}); and the words (pure) run on a worker too when there is one.
 */
public final class HuntCreateJob implements Stepper {
    /** Everything a hunt needs. {@code id} also seeds the riddle wordings, so a hunt's text is stable. */
    public static final class Request {
        public String id;
        public String world;
        public String player;
        public Pos start;
        public HuntMode mode = HuntMode.EASY;
        /** Null = the mode's default style. */
        public String style;
        public long nowMs;
        public HuntSettings settings = new HuntSettings();
        /** Region histogram etc. for the words; may be null. */
        public SiteContext ctx;
        /** The surface, for overland legs from {@link #start} to the cave mouth; null = no overland part. */
        public SurfaceSource surface;
        /** The outside owner's key, kept on the hunt (see {@link Hunt#owner}); null for {@code /hm hunt}. */
        public String owner;
        /**
         * When set, the hunt's site is this node and no other (a quest that already chose its route, HM-D027): the
         * picker routes to it and picks the checkpoints as usual, and the hunt fails "noSite" if it can't be used.
         */
        public String siteId;
    }

    private enum Phase { NET, PICK, PLACE, MARKS, OVERLAND, WORDS, DONE }

    private final Request req;
    private final ChunkSource src;
    private final WorldView view;
    private final Lang lang;
    private final VoidAnalysis analysis;
    private final HuntSettings.ModeRule rule;
    private final SitePicker.Limits limits;
    private Stepper voids;
    private Network net;
    private Phase phase = Phase.NET;
    private SitePicker.Picker picker;
    /** Why sites were turned down for the chest (each "site: counts"), for the adapter's log. */
    public final List<String> placeLog = new java.util.ArrayList<>();
    /** Sites tried that had no reachable spot for the chest (V1.2 §2.1): the picker tries the next best. */
    private final java.util.Set<String> noSpot = new java.util.HashSet<>();
    /** Sites tried before giving up with "noFloor". */
    static final int MAX_SITE_TRIES = 6;
    private SitePicker.Pick pick;
    private final List<BlockChange> changes = new ArrayList<>();
    private Pos markAt;
    private int markIndex;
    private TreasurePlacer.Planner placer;
    private TreasurePlacer.Occurs markCheck;
    private String markKey;
    /** The last candidate that exists, used when every candidate occurs nearby: a buried chest always has a mark. */
    private String markFallback;
    /** The mark placed, for the note's last stanza; null when none (Easy). */
    private String placedMark;
    private OverlandPlanner.Job overland;
    /**
     * Another grain starts only with this much of the slice left (microseconds): a grain is a section read, a layer
     * of the chest's or a mark's search, or a piece of the overland plan, each well under a millisecond.
     */
    static final long GRAIN_MICROS = 1000;
    /** Those grains, measured: on a server a section read alone was about 1 ms on average (self-test, 2026-11-11). */
    private final Cost grainCost = new Cost(GRAIN_MICROS);
    private final List<OverlandLeg> legs = new ArrayList<>();
    private HuntNote note;
    private String style;
    private boolean computing;
    private Supplier<Object> computation;
    private Hunt hunt;
    private String failure;

    /** Analyzes the area within the settings' radius of the start (plus a chunk) first. */
    public HuntCreateJob(ChunkSource src, NetworkParams params, Lang lang, Request req) {
        this.req = req;
        this.src = src;
        this.view = new WorldView(src);
        this.lang = lang;
        this.rule = req.settings.rule(req.mode);
        this.limits = SitePicker.limits(rule, req.settings.radius);
        int size = src.sectionSize();
        int r = req.settings.radius + size;
        this.analysis = new VoidAnalysis(view, req.world, params);
        analysis.add(Math.floorDiv(req.start.x - r, size), Math.floorDiv(req.start.z - r, size),
            Math.floorDiv(req.start.x + r, size), Math.floorDiv(req.start.z + r, size), src.minSection(), src.maxSection());
    }

    /** Uses a network already analyzed (the survey's area, or the places cache). */
    public HuntCreateJob(ChunkSource src, Network net, Lang lang, Request req) {
        this.req = req;
        this.src = src;
        this.view = new WorldView(src);
        this.lang = lang;
        this.rule = req.settings.rule(req.mode);
        this.limits = SitePicker.limits(rule, req.settings.radius);
        this.analysis = null;
        this.net = net;
    }

    /** Where the job is, for measuring tests. */
    public String state() {
        return phase.name();
    }

    /** Diagnostics: the longest grain of each phase that ran here, in microseconds. */
    private final halsmapper.core.work.PartTimes parts = new halsmapper.core.work.PartTimes("net", "pick", "place", "marks", "overland", "words", "done");

    /** Grains run per phase (each a pass of the step's loop). */
    private final int[] grains = new int[Phase.values().length];

    /** The longest grain of each phase and how many ran, for the self-test's log. */
    public String timings() {
        StringBuilder b = new StringBuilder(parts.toString()).append("; grains");
        for (int k = 0; k < grains.length; k++) if (grains[k] > 0) b.append(' ').append(Phase.values()[k].name().toLowerCase(java.util.Locale.ROOT)).append(' ').append(grains[k]);
        return b.toString();
    }

    public Hunt hunt() {
        return hunt;
    }

    /** The network used (for the places cache). */
    public Network network() {
        return net;
    }

    /** The mode's distances as used, after clamping to the area. */
    public SitePicker.Limits limits() {
        return limits;
    }

    @Override
    public String failure() {
        return failure;
    }

    @Override
    public Supplier<Object> computation() {
        return computation;
    }

    @Override
    public Status step(Slice slice) {
        if (computing) {
            computing = false;
            computation = null;
            Object r = slice.result();
            if (phase == Phase.PICK) {
                pick = (SitePicker.Pick) r;
                if (pick == null) return fail("noSite");
                phase = Phase.PLACE;
            } else if (phase == Phase.WORDS) {
                note = (HuntNote) r;
                finish();
                return Status.DONE;
            }
        }
        // Each phase does its own grain (the network and the picker check the slice themselves), then the slice is
        // checked before the next: checking first would spend a grain the phase never gets.
        while (true) {
            // The phases with grains of their own here (the network and the picker check the slice themselves).
            boolean measured = phase == Phase.PLACE || phase == Phase.MARKS || phase == Phase.OVERLAND;
            Phase was = phase;
            long t = Cost.mark(slice);
            switch (phase) {
                case NET:
                    if (net == null) {
                        if (voids == null) voids = analysis.job();
                        if (voids.step(slice) != Status.DONE) return Status.CONTINUE;
                        net = analysis.network();
                    }
                    picker = new SitePicker.Picker(net, req.start, rule, limits, noSpot, req.siteId);
                    phase = Phase.PICK;
                    break;
                case PICK:
                    if (slice.workersAvailable()) {
                        if (!slice.workerRoom()) return Status.CONTINUE;
                        final SitePicker.Picker p = picker;
                        computation = () -> {
                            while (!p.finished()) p.next();
                            return p.result();
                        };
                        computing = true;
                        return Status.COMPUTE;
                    }
                    if (picker.step(slice) != Status.DONE) return Status.CONTINUE;
                    pick = picker.result();
                    if (pick == null) return fail("noSite");
                    phase = Phase.PLACE;
                    break;
                case PLACE:
                    if (!place()) break;
                    if (changes.isEmpty()) {
                        noSpot.add(pick.site.id);
                        if (noSpot.size() >= MAX_SITE_TRIES) return fail("noFloor");
                        picker = new SitePicker.Picker(net, req.start, rule, limits, noSpot, req.siteId);
                        pick = null;
                        markAt = null;
                        phase = Phase.PICK;
                        break;
                    }
                    phase = markAt != null ? Phase.MARKS : Phase.OVERLAND;
                    break;
                case MARKS:
                    if (nextMark()) phase = Phase.OVERLAND;
                    break;
                case OVERLAND:
                    if (req.surface != null) {
                        if (overland == null) {
                            Pos outside = picker != null ? picker.mouth(pick.entrance) : RouteShape.spot(pick.entrance);
                            overland = new OverlandPlanner.Job(req.surface, req.start, outside, new OverlandPlanner.Params());
                        }
                        if (!overland.step()) break;
                        legs.addAll(overland.plan().legs);
                        overland = null;
                    }
                    style = req.style != null ? req.style : req.mode.defaultStyle;
                    phase = Phase.WORDS;
                    break;
                case WORDS:
                    if (slice.workersAvailable()) {
                        if (!slice.workerRoom()) return Status.CONTINUE;
                        computation = this::words;
                        computing = true;
                        return Status.COMPUTE;
                    }
                    note = words();
                    finish();
                    return Status.DONE;
                default:
                    return Status.DONE;
            }
            if (measured) grainCost.measure(t, slice);
            parts.note(was.ordinal(), t, slice);
            grains[was.ordinal()]++;
            if (slice.expired()) return Status.CONTINUE;
            if (!grainCost.fits(slice)) return Status.CONTINUE;
        }
    }

    private Status fail(String why) {
        failure = why;
        phase = Phase.DONE;
        return Status.FAILED;
    }

    /**
     * The chest (and floor) on the game thread, a grain per call (a section read, or a layer of the search); true
     * when planned. Medium's mark is checked after, in {@link #nextMark}.
     */
    private boolean place() {
        HuntSettings s = req.settings;
        boolean marked = req.mode.treasure == HuntMode.Treasure.BURIED_MARK || req.mode.treasure == HuntMode.Treasure.BURIED_QUIET;
        if (placer == null) {
            HuntSettings ps = s;
            if (marked) {
                ps = s.copy();
                ps.marks.clear();
            }
            placer = new TreasurePlacer.Planner(view, pick.site, pick.route, req.mode, ps);
        }
        if (!placer.step()) return false;
        if (placer.result().isEmpty()) placeLog.add(pick.site.id + ": " + placer.diag);
        changes.addAll(placer.result());
        placer = null;
        if (marked) {
            for (BlockChange c : changes) {
                // Medium's mark sits on the floor over the chest; Hard's quiet mark is the floor block itself.
                if (c.purpose.equals("floor")) markAt = quiet() ? c.pos : c.pos.offset(0, 1, 0);
            }
        }
        return true;
    }

    /**
     * A grain of the marks per call (a candidate's check, a layer or a section read at a time); true when the marks
     * are done (one placed, or none fits).
     */
    private boolean quiet() {
        return req.mode.treasure == HuntMode.Treasure.BURIED_QUIET;
    }

    private boolean nextMark() {
        HuntSettings s = req.settings;
        List<String> list = quiet() ? s.quiet : s.marks;
        int clear = quiet() ? s.quietClear : s.markClear;
        if (markCheck == null) {
            while (markIndex < list.size()) {
                String key = list.get(markIndex++);
                BlockInfo b = view.blocks().byKey(key);
                if (b == null) continue;
                markKey = key;
                markFallback = key;
                markCheck = new TreasurePlacer.Occurs(view, markAt, clear, b.id);
                return false;
            }
            // Every candidate occurs nearby: use the last one anyway (V1.2 §2.2: a buried chest always has a mark).
            if (markFallback != null) setMark(markFallback);
            return true;
        }
        if (!markCheck.step()) return false;
        boolean found = markCheck.found();
        markCheck = null;
        if (found) return false;
        setMark(markKey);
        return true;
    }

    private void setMark(String key) {
        placedMark = key;
        if (quiet()) {
            // The quiet mark replaces the floor block over the chest; breaking it still finds the chest.
            for (int i = 0; i < changes.size(); i++) {
                BlockChange c = changes.get(i);
                if (c.purpose.equals("floor")) changes.set(i, new BlockChange(c.pos, key, c.before, "floor"));
            }
            return;
        }
        BlockInfo here = view.info(markAt.x, markAt.y, markAt.z);
        changes.add(new BlockChange(markAt, key, here == null ? null : here.key, "mark"));
    }

    /** The directions and the note: pure, so it may run on a worker. */
    private HuntNote words() {
        PathDescriber.Options o = new PathDescriber.Options();
        o.style = style;
        o.seed = req.id;
        o.whatKey = "directions.what.treasure";
        o.ctx = req.ctx;
        o.overland.addAll(legs);
        Directions d = new PathDescriber(lang, src.blocks(), null).describe(net, pick.route, o);
        boolean byStanza = req.settings.progressiveNote && req.mode.note == HuntMode.Note.BY_STANZA;
        HuntNote n = HuntNote.of(d, lang.get("directions.note.titleHunt"), lang.get("directions.note.author"), req.settings.stepsPerPage, byStanza);
        if (placedMark != null && !n.steps.isEmpty()) {
            // The last stanza names the mark (V1.2 §2.2, §2.6): Hard's quiet mark is findable only from the note.
            String key = "directions.hunt.dig." + (Directions.RIDDLE.equals(style) ? "riddle" : "plain");
            String text = lang.get(key, "mark", markName(placedMark));
            n.steps.add(Character.toUpperCase(text.charAt(0)) + text.substring(1) + ".");
            n.routeIndex.add(n.routeIndex.get(n.routeIndex.size() - 1));
        }
        return n;
    }

    /** A mark in words: {@code hunt.mark.<key>} from the language files, else "the " and the block's name. */
    private String markName(String key) {
        if (lang.has("directions.hunt.mark." + key)) return lang.get("directions.hunt.mark." + key);
        return "the " + halsmapper.core.find.Names.block(src.blocks(), key).toLowerCase(java.util.Locale.ROOT);
    }

    /** Easy's lights: a point at most this many blocks after the last, along the route (2026-11-15). */
    public static final int TRAIL_SPACING = 6;

    /**
     * Easy's trail of lights (playtest, 2026-11-15: "a light marker, each within sight of another"): along the route's
     * legs, a point at every bend of more than 30 degrees and at most {@link #TRAIL_SPACING} blocks after the last, so
     * each is in sight of the one before in a tunnel. Each point is tagged with the route node its leg starts from.
     */
    static List<Hunt.TrailPoint> trail(Network net, halsmapper.core.path.Route route) {
        List<Hunt.TrailPoint> out = new java.util.ArrayList<>();
        Pos last = null;
        int lastHeading = Integer.MIN_VALUE;
        for (int e = 0; e < route.edges.size(); e++) {
            halsmapper.core.network.Edge edge = net.edge(route.edges.get(e));
            if (edge == null) continue;
            List<Pos> pts = halsmapper.core.path.PathFinder.leg(net, edge, !route.reversed.get(e));
            for (int k = 0; k < pts.size(); k++) {
                Pos p = pts.get(k);
                if (last == null) {
                    out.add(new Hunt.TrailPoint(p, e));
                    last = p;
                    continue;
                }
                // Fill a long straight leg so no two lights are more than the spacing apart.
                while (last.distance(p) > TRAIL_SPACING) {
                    double t = (double) TRAIL_SPACING / last.distance(p);
                    Pos q = new Pos((int) Math.round(last.x + (p.x - last.x) * t), (int) Math.round(last.y + (p.y - last.y) * t),
                        (int) Math.round(last.z + (p.z - last.z) * t));
                    if (q.equals(last)) break;
                    out.add(new Hunt.TrailPoint(q, e));
                    last = q;
                }
                int h = (p.x == last.x && p.z == last.z) ? lastHeading : halsmapper.core.geom.Compass.heading(p.x - last.x, p.z - last.z);
                boolean bend = lastHeading != Integer.MIN_VALUE && h != Integer.MIN_VALUE && Math.abs(halsmapper.core.geom.Compass.turn(lastHeading, h)) > 30;
                if ((bend || last.distance(p) >= TRAIL_SPACING) && !p.equals(last)) {
                    out.add(new Hunt.TrailPoint(p, e));
                    last = p;
                }
                if (h != Integer.MIN_VALUE) lastHeading = h;
            }
        }
        return out;
    }

    /**
     * The trail ends at the chest, not at the site's node (2026-11-15 check on the playtest's route: the chest sat on the floor
     * reached from the way in, and the trail ran on to the chamber's lowest point, 10 blocks below it). The lights after
     * the one nearest the chest go, and the chest's own spot is the last light.
     */
    static void endAtChest(Hunt h) {
        BlockChange chest = h.change("chest");
        if (chest == null || h.trail.isEmpty()) return;
        int best = 0;
        long bd = Long.MAX_VALUE;
        for (int i = 0; i < h.trail.size(); i++) {
            long d = h.trail.get(i).pos.dist2(chest.pos);
            if (d < bd) {
                bd = d;
                best = i;
            }
        }
        int ri = h.trail.get(best).routeIndex;
        while (h.trail.size() > best + 1) h.trail.remove(h.trail.size() - 1);
        Pos last = h.trail.get(best).pos;
        if (!last.equals(chest.pos)) {
            // The chest can stand farther than a light's spacing from the nearest light (2026-11-18): fill the gap,
            // so no two lights are more than TRAIL_SPACING apart all the way to it.
            int k = (int) Math.ceil(Math.sqrt((double) last.dist2(chest.pos)) / TRAIL_SPACING);
            for (int t = 1; t < k; t++) {
                h.trail.add(new Hunt.TrailPoint(new Pos(last.x + (int) Math.round((double) (chest.pos.x - last.x) * t / k),
                    last.y + (int) Math.round((double) (chest.pos.y - last.y) * t / k),
                    last.z + (int) Math.round((double) (chest.pos.z - last.z) * t / k)), ri));
            }
            h.trail.add(new Hunt.TrailPoint(chest.pos, ri));
        }
    }

    private void finish() {
        Hunt h = new Hunt(req.id);
        h.world = req.world;
        h.player = req.player;
        h.mode = req.mode;
        h.owner = req.owner;
        h.style = style;
        h.createdMs = req.nowMs;
        h.start = req.start;
        h.entranceId = pick.entrance.id;
        h.entrancePos = RouteShape.spot(pick.entrance);
        h.siteId = pick.site.id;
        h.sitePos = RouteShape.spot(pick.site);
        for (int i : pick.checkpoints) {
            Node n = net.node(pick.route.nodes.get(i));
            h.checkpoints.add(new Hunt.Checkpoint(n.id, RouteShape.spot(n), i));
        }
        h.changes.addAll(changes);
        if (req.mode.checkpointFeedback == HuntMode.Feedback.LIGHT_MARKER) {
            h.trail.addAll(trail(net, pick.route));
            endAtChest(h);
        }
        h.note = note;
        h.notice = limits.clamped;
        hunt = h;
        phase = Phase.DONE;
    }
}
