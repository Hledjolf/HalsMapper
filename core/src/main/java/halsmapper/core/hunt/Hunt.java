package halsmapper.core.hunt;

import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One treasure hunt's state (design V1.2 §2): what was picked, the note, the checkpoints, the blocks placed,
 * and how far the hunter has got. Saved in {@code hunts.json} by {@link HuntRunner}.
 */
public final class Hunt {
    public enum Status { ACTIVE, FOUND, TAKEN, CANCELLED }

    /** A node on the route the hunter passes: the entrance, junctions, chambers (V1.2 §2.4 step 3). */
    /** A light on Easy's trail (2026-11-15, playtest: "a light marker, each within sight of another"). */
    public static final class TrailPoint {
        public final Pos pos;
        /** The route node the point's leg starts from (0 = the entrance): lit once the hunter is past that node. */
        public final int routeIndex;

        public TrailPoint(Pos pos, int routeIndex) {
            this.pos = pos;
            this.routeIndex = routeIndex;
        }
    }

    public static final class Checkpoint {
        public final String nodeId;
        public final Pos pos;
        /** Index of the node on the underground route (0 = the entrance). */
        public final int routeIndex;

        public Checkpoint(String nodeId, Pos pos, int routeIndex) {
            this.nodeId = nodeId;
            this.pos = pos;
            this.routeIndex = routeIndex;
        }
    }

    public final String id;
    public String world;
    public String player;
    public HuntMode mode;
    public String style;
    public long createdMs;
    public Pos start;
    public String entranceId;
    public Pos entrancePos;
    public String siteId;
    public Pos sitePos;
    public final List<Checkpoint> checkpoints = new ArrayList<>();
    /** Checkpoints reached so far, in order. */
    public int reached;
    /** The blocks placed for the hunt (chest first). */
    public final List<BlockChange> changes = new ArrayList<>();
    public HuntNote note;
    public Status status = Status.ACTIVE;
    /** The chest was opened or its floor broken by anyone: cleanup leaves it. */
    public boolean touched;
    /**
     * The chest holds its items. Set by the adapter once the chest's chunk is live (a container exists only in a
     * ticking chunk, near a player), so the hunt remembers it across restarts.
     */
    public boolean filled;
    /**
     * Who started the hunt from outside, by a key of theirs (a quest instance, HM-D026/HM-D027); null for
     * {@code /hm hunt}. One hunt per owner key: starting again returns the same hunt, clearing removes it.
     */
    public String owner;
    /** Not saved: a note for the operator from creation, e.g. that the mode's distance was clamped to the area. */
    public String notice;
    /** Not saved: when Easy's glow was last sent. */
    public long lastGlowMs = Long.MIN_VALUE;
    /** Easy's trail of lights along the route, in route order; empty in other modes. */
    public final List<TrailPoint> trail = new ArrayList<>();

    public Hunt(String id) {
        this.id = id;
    }

    /** The marker owner for Easy's per-node markers (V1.2 §2.6). */
    public String markerOwner(String modId) {
        return "quest:" + modId + ":hunt:" + id;
    }

    public BlockChange change(String purpose) {
        for (BlockChange c : changes) {
            if (c.purpose.equals(purpose)) return c;
        }
        return null;
    }

    /** The next checkpoint to reach, or null when all are reached. */
    public Checkpoint next() {
        return reached < checkpoints.size() ? checkpoints.get(reached) : null;
    }

    // ---------------------------------------------------------------------------------------------------
    // JSON (hunts.json)
    // ---------------------------------------------------------------------------------------------------

    static Object pos(Pos p) {
        if (p == null) return null;
        List<Object> l = new ArrayList<>();
        l.add((long) p.x);
        l.add((long) p.y);
        l.add((long) p.z);
        return l;
    }

    static Pos pos(Object o) {
        List<Object> l = Json.arr(o);
        if (l == null || l.size() != 3) return null;
        return new Pos((int) (long) (Long) l.get(0), (int) (long) (Long) l.get(1), (int) (long) (Long) l.get(2));
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("world", world);
        m.put("player", player);
        m.put("mode", mode.id());
        m.put("style", style);
        m.put("created", createdMs);
        m.put("start", pos(start));
        m.put("entrance", entranceId);
        m.put("entrancePos", pos(entrancePos));
        m.put("site", siteId);
        m.put("sitePos", pos(sitePos));
        List<Object> cps = new ArrayList<>();
        for (Checkpoint c : checkpoints) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("node", c.nodeId);
            cm.put("pos", pos(c.pos));
            cm.put("routeIndex", (long) c.routeIndex);
            cps.add(cm);
        }
        m.put("checkpoints", cps);
        if (!trail.isEmpty()) {
            List<Object> tr = new ArrayList<>();
            for (TrailPoint t : trail) {
                List<Object> e = new ArrayList<>();
                e.add((long) t.pos.x);
                e.add((long) t.pos.y);
                e.add((long) t.pos.z);
                e.add((long) t.routeIndex);
                tr.add(e);
            }
            m.put("trail", tr);
        }
        m.put("reached", (long) reached);
        List<Object> ch = new ArrayList<>();
        for (BlockChange c : changes) ch.add(c.toJson());
        m.put("changes", ch);
        m.put("note", note == null ? null : note.toJson());
        m.put("status", status.name().toLowerCase(java.util.Locale.ROOT));
        m.put("touched", touched);
        if (owner != null) m.put("owner", owner);
        m.put("filled", filled);
        return m;
    }

    public static Hunt fromJson(Object o) {
        Map<String, Object> m = Json.obj(o);
        if (m == null || !(m.get("id") instanceof String)) return null;
        Hunt h = new Hunt((String) m.get("id"));
        h.world = Json.str(m, "world", null);
        h.player = Json.str(m, "player", null);
        h.mode = HuntMode.byId(Json.str(m, "mode", "hard"));
        if (h.mode == null) h.mode = HuntMode.HARD;
        h.style = Json.str(m, "style", h.mode.defaultStyle);
        h.createdMs = Json.num(m, "created", 0);
        h.start = pos(m.get("start"));
        h.entranceId = Json.str(m, "entrance", null);
        h.entrancePos = pos(m.get("entrancePos"));
        h.siteId = Json.str(m, "site", null);
        h.sitePos = pos(m.get("sitePos"));
        List<Object> cps = Json.arr(m.get("checkpoints"));
        if (cps != null) {
            for (Object c : cps) {
                Map<String, Object> cm = Json.obj(c);
                if (cm == null) continue;
                h.checkpoints.add(new Checkpoint(Json.str(cm, "node", null), pos(cm.get("pos")), (int) Json.num(cm, "routeIndex", 0)));
            }
        }
        List<Object> tr = Json.arr(m.get("trail"));
        if (tr != null) {
            for (Object t : tr) {
                List<Object> e = Json.arr(t);
                if (e == null || e.size() < 4) continue;
                h.trail.add(new TrailPoint(new Pos(((Number) e.get(0)).intValue(), ((Number) e.get(1)).intValue(),
                    ((Number) e.get(2)).intValue()), ((Number) e.get(3)).intValue()));
            }
        }
        h.reached = (int) Json.num(m, "reached", 0);
        List<Object> ch = Json.arr(m.get("changes"));
        if (ch != null) {
            for (Object c : ch) {
                BlockChange b = BlockChange.fromJson(c);
                if (b != null) h.changes.add(b);
            }
        }
        h.note = HuntNote.fromJson(m.get("note"));
        String st = Json.str(m, "status", "active");
        for (Status s : Status.values()) {
            if (s.name().equalsIgnoreCase(st)) h.status = s;
        }
        h.touched = Json.bool(m, "touched", false);
        h.owner = Json.str(m, "owner", null);
        // Hunts saved before chests were filled count as filled: their chests were placed empty long ago.
        h.filled = Json.bool(m, "filled", true);
        return h;
    }
}
