package halsmapper.core.hunt;

import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs hunts by themselves, without QuestGenerator (design V1.2 §2.8, "Meanwhile"): the adapter feeds it player
 * positions each tick and chest-open and block-break events, and carries out the {@link HuntEvent}s it returns.
 * The three modes differ only in their switches ({@link HuntMode}).
 */
public final class HuntRunner {
    private final Map<String, Hunt> hunts = new LinkedHashMap<>();
    private final HuntSettings settings;
    private final String modId;

    /** {@code modId}: Hal's Mapper's own mod id, for marker owners ({@code Hledjolf:HalsMapper} on Hytale). */
    public HuntRunner(HuntSettings settings, String modId) {
        this.settings = settings;
        this.modId = modId;
    }

    public List<Hunt> hunts() {
        return new ArrayList<>(hunts.values());
    }

    /** The hunt an outside owner started (see {@link Hunt#owner}), or null. */
    public Hunt byOwner(String owner) {
        if (owner == null) return null;
        for (Hunt h : hunts.values()) if (owner.equals(h.owner)) return h;
        return null;
    }

    public Hunt hunt(String id) {
        return hunts.get(id);
    }

    /** The active hunts of a player, oldest first. */
    public List<Hunt> huntsOf(String player) {
        List<Hunt> out = new ArrayList<>();
        for (Hunt h : hunts.values()) {
            if (h.status == Hunt.Status.ACTIVE && h.player.equals(player)) out.add(h);
        }
        return out;
    }

    /**
     * Starts a hunt the adapter has placed (its {@link Hunt#changes} are in the world): the note, and for Easy the
     * first glow and marker.
     */
    public List<HuntEvent> start(Hunt h, long nowMs) {
        hunts.put(h.id, h);
        List<HuntEvent> out = new ArrayList<>();
        if (h.mode.note != HuntMode.Note.NONE) out.add(note(h));
        if (h.mode.checkpointFeedback == HuntMode.Feedback.LIGHT_MARKER) nextMarker(h, out);
        return out;
    }

    /** One tick: players' positions by player id. Checkpoints, Easy's glow. */
    public List<HuntEvent> tick(long nowMs, Map<String, Pos> players) {
        List<HuntEvent> out = new ArrayList<>();
        long r2 = (long) settings.reachWithin * settings.reachWithin;
        for (Hunt h : hunts.values()) {
            if (h.status != Hunt.Status.ACTIVE) continue;
            Pos p = players.get(h.player);
            if (p == null) continue;
            Hunt.Checkpoint next = h.next();
            if (next != null && next.pos.dist2(p) <= r2) {
                HuntEvent e = new HuntEvent(HuntEvent.Type.CHECKPOINT, h.id, h.player);
                e.index = h.reached;
                e.pos = next.pos;
                e.visible = h.mode.checkpointFeedback != HuntMode.Feedback.NONE;
                out.add(e);
                h.reached++;
                if (h.note != null && h.note.progressive && h.mode.note != HuntMode.Note.NONE) out.add(note(h));
                if (h.mode.checkpointFeedback == HuntMode.Feedback.LIGHT_MARKER) {
                    HuntEvent rm = new HuntEvent(HuntEvent.Type.MARKER_REMOVE, h.id, h.player);
                    rm.owner = h.markerOwner(modId);
                    out.add(rm);
                    nextMarker(h, out);
                    h.lastGlowMs = Long.MIN_VALUE;
                }
            }
            if (h.mode.checkpointFeedback == HuntMode.Feedback.LIGHT_MARKER
                && (h.lastGlowMs == Long.MIN_VALUE || nowMs - h.lastGlowMs >= settings.glowEveryMs)) {
                int before = out.size();
                trailGlows(h, p, out);
                Pos target = glowTarget(h);
                long g2 = (long) settings.glowRange * settings.glowRange;
                if (target != null && target.dist2(p) <= g2) {
                    HuntEvent e = new HuntEvent(HuntEvent.Type.GLOW, h.id, h.player);
                    e.pos = target;
                    out.add(e);
                }
                if (out.size() > before) h.lastGlowMs = nowMs;
            }
        }
        return out;
    }

    /** Trail lights shown at once: the next ones ahead of the hunter, within the glow's range. */
    static final int TRAIL_LIGHTS = 6;

    /**
     * Easy's trail (2026-11-15): the lights from the last checkpoint reached onward, the first {@link #TRAIL_LIGHTS}
     * ahead of the trail point nearest the hunter, within the glow's range. Each is in sight of the one before.
     */
    private void trailGlows(Hunt h, Pos p, List<HuntEvent> out) {
        int from = h.reached == 0 ? 0 : h.checkpoints.get(h.reached - 1).routeIndex;
        int nearest = -1;
        long best = Long.MAX_VALUE;
        for (int i = 0; i < h.trail.size(); i++) {
            Hunt.TrailPoint t = h.trail.get(i);
            if (t.routeIndex < from) continue;
            long d = t.pos.dist2(p);
            if (d < best) {
                best = d;
                nearest = i;
            }
        }
        if (nearest < 0) return;
        long g2 = (long) settings.glowRange * settings.glowRange;
        for (int i = nearest, n = 0; i < h.trail.size() && n < TRAIL_LIGHTS; i++, n++) {
            Pos at = h.trail.get(i).pos;
            if (at.dist2(p) > g2) break;
            HuntEvent e = new HuntEvent(HuntEvent.Type.GLOW, h.id, h.player);
            e.pos = at;
            out.add(e);
        }
    }

    /** Easy lights the next node; once every node is reached, the treasure's spot. */
    private Pos glowTarget(Hunt h) {
        Hunt.Checkpoint next = h.next();
        if (next != null) return next.pos;
        BlockChange chest = h.change("chest");
        return chest == null ? h.sitePos : chest.pos;
    }

    private void nextMarker(Hunt h, List<HuntEvent> out) {
        Hunt.Checkpoint next = h.next();
        HuntEvent e = new HuntEvent(HuntEvent.Type.MARKER_ADD, h.id, h.player);
        e.owner = h.markerOwner(modId);
        e.pos = next != null ? next.pos : glowTarget(h);
        e.index = h.reached;
        out.add(e);
    }

    private HuntEvent note(Hunt h) {
        HuntEvent e = new HuntEvent(HuntEvent.Type.NOTE_UPDATE, h.id, h.player);
        if (h.note != null) e.note = h.note.metadata(h.id, h.checkpoints, h.reached);
        return e;
    }

    /** A container was opened at {@code at} by {@code player}. */
    public List<HuntEvent> containerOpened(Pos at, String player) {
        return found(at, player, false);
    }

    /** A block was broken at {@code at} by {@code player}: the floor over a buried chest counts as finding it. */
    public List<HuntEvent> blockBroken(Pos at, String player) {
        return found(at, player, true);
    }

    private List<HuntEvent> found(Pos at, String player, boolean broken) {
        List<HuntEvent> out = new ArrayList<>();
        for (Hunt h : hunts.values()) {
            if (h.status != Hunt.Status.ACTIVE) continue;
            BlockChange chest = h.change("chest");
            BlockChange floor = h.change("floor");
            boolean hit = (chest != null && chest.pos.equals(at)) || (broken && floor != null && floor.pos.equals(at));
            if (!hit) continue;
            h.touched = true;
            boolean hunter = h.player.equals(player);
            h.status = hunter ? Hunt.Status.FOUND : Hunt.Status.TAKEN;
            out.add(new HuntEvent(hunter ? HuntEvent.Type.FOUND : HuntEvent.Type.TAKEN, h.id, h.player));
            if (h.mode.checkpointFeedback == HuntMode.Feedback.LIGHT_MARKER) {
                HuntEvent rm = new HuntEvent(HuntEvent.Type.MARKER_REMOVE, h.id, h.player);
                rm.owner = h.markerOwner(modId);
                out.add(rm);
            }
        }
        return out;
    }

    /** Cancels a hunt; returns the cleanup (V1.2 §2.7) for the adapter to apply. Empty when unknown. */
    public List<BlockChange> cancel(String id) {
        Hunt h = hunts.get(id);
        if (h == null) return new ArrayList<>();
        if (h.status == Hunt.Status.ACTIVE) h.status = Hunt.Status.CANCELLED;
        return cleanup(h);
    }

    /** Removes a finished or cancelled hunt from the book and returns its cleanup. */
    public List<BlockChange> remove(String id) {
        List<BlockChange> c = cancel(id);
        hunts.remove(id);
        return c;
    }

    /**
     * The blocks to restore (V1.2 §2.7): the chest only if still unopened and untouched; the floor over a buried
     * chest; Medium's mark. Each change sets {@code key} back to what was {@code before}.
     */
    public static List<BlockChange> cleanup(Hunt h) {
        List<BlockChange> out = new ArrayList<>();
        for (BlockChange c : h.changes) {
            switch (c.purpose) {
                case "chest":
                    if (!h.touched && h.status != Hunt.Status.FOUND) out.add(new BlockChange(c.pos, c.before, c.key, "chest"));
                    break;
                case "floor":
                    out.add(new BlockChange(c.pos, c.before, null, "floor"));
                    break;
                case "mark":
                    out.add(new BlockChange(c.pos, c.before, c.key, "mark"));
                    break;
                default:
                    break;
            }
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------------------
    // hunts.json
    // ---------------------------------------------------------------------------------------------------

    public static final int SCHEMA = 1;

    public String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema", (long) SCHEMA);
        List<Object> list = new ArrayList<>();
        for (Hunt h : hunts.values()) list.add(h.toJson());
        m.put("hunts", list);
        return Json.pretty(m);
    }

    /** Loads hunts.json, replacing what's held. Returns how many entries were skipped as unreadable. */
    public int load(String jsonText) {
        Map<String, Object> m = Json.parseObject(jsonText);
        hunts.clear();
        int bad = 0;
        List<Object> list = Json.arr(m.get("hunts"));
        if (list == null) return 0;
        for (Object o : list) {
            Hunt h = Hunt.fromJson(o);
            if (h == null) {
                bad++;
                continue;
            }
            hunts.put(h.id, h);
        }
        return bad;
    }
}
