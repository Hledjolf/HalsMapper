package halsmapper.core.markers;

import halsmapper.core.json.Json;
import halsmapper.core.util.Hash64;
import halsmapper.core.util.XorShift32;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The marker book (V1.0 §4, contract §3): every marker in one world set, with owners, viewers, caps, expiry and
 * vague placement. The adapter's map provider asks {@link #drawFor} per player on each map update.
 *
 * <p>Ids are {@code hm:<owner>:<n>}, with one counter for the whole book that is saved with it, so an id is never
 * reused. Order is insertion order, so every listing is deterministic.
 */
public final class MarkerBook {
    /** HM's icon names (contract §3 plus V1.0 §4.1). The adapter maps each to a game icon. */
    public static final List<String> ICONS = List.of("poi", "quest", "treasure", "npc", "danger", "entrance", "route",
        "ore", "fluid", "prefab", "change", "mob", "spawner");

    public static final int SCHEMA = 1;
    public static final int MAX_LABEL = 48;
    public static final int MIN_RADIUS = 8;
    public static final int MAX_RADIUS = 256;

    /** Operator settings (Mod Settings Manager, Op Only). */
    public static final class Settings {
        public int perViewerCap = 100;
        public int perModCap = 500;
        /** {@code circle} where the game can draw areas (probe P4), else {@code offsetPin}. */
        public String vagueMode = "offsetPin";
        /** Mod markers are still accepted but never drawn. */
        public boolean modMarkersOff;
    }

    /** What to add. Fill the fields, then {@link MarkerBook#add}. */
    public static final class Spec {
        public String owner;
        public String modId;
        public WorldPos pos;
        public String label;
        public String icon = "poi";
        public boolean vague;
        public int radius;
        public final List<String> players = new ArrayList<>();
        public boolean ops;
        public boolean all;
        public long expires;
        public String source = "api";
    }

    /** add's answer: ok with an id, or a contract reason code (§1.4) and the field. */
    public static final class Outcome {
        public final boolean ok;
        public final String id;
        public final String reason;
        public final String field;

        private Outcome(boolean ok, String id, String reason, String field) {
            this.ok = ok;
            this.id = id;
            this.reason = reason;
            this.field = field;
        }

        static Outcome ok(String id) {
            return new Outcome(true, id, null, null);
        }

        static Outcome refused(String reason, String field) {
            return new Outcome(false, null, reason, field);
        }
    }

    public final Settings settings;
    private final Clock clock;
    private final Map<String, Marker> markers = new LinkedHashMap<>();
    private long next = 1;
    /** Mods loaded now; null = treat every mod as loaded (before the adapter says). */
    private Set<String> loadedMods;

    public MarkerBook(Clock clock, Settings settings) {
        this.clock = clock;
        this.settings = settings;
    }

    public MarkerBook(Clock clock) {
        this(clock, new Settings());
    }

    /** The mods loaded now. Markers of other mods are hidden, not deleted (contract §3). */
    public void setLoadedMods(Set<String> mods) {
        this.loadedMods = mods == null ? null : new HashSet<>(mods);
    }

    public Outcome add(Spec s) {
        long now = clock.nowMillis();
        expire();
        if (s.owner == null || s.owner.isEmpty() || Owners.kind(s.owner) == null) return Outcome.refused("badArgument", "owner");
        if (s.pos == null) return Outcome.refused("badArgument", "pos");
        if (s.label == null || s.label.isEmpty() || s.label.length() > MAX_LABEL) return Outcome.refused("badArgument", "label");
        String icon = s.icon == null ? "poi" : s.icon;
        if (!ICONS.contains(icon)) return Outcome.refused("badIcon", "icon");
        if (s.vague && (s.radius < MIN_RADIUS || s.radius > MAX_RADIUS)) return Outcome.refused("badArgument", "radius");
        if (s.players.isEmpty() && !s.ops && !s.all) return Outcome.refused("badArgument", "viewers");
        if (s.expires != 0 && s.expires <= now) return Outcome.refused("badArgument", "expires");
        for (String p : s.players) {
            if (p == null || p.isEmpty()) return Outcome.refused("badArgument", "viewers");
            if (countForViewer(p) >= settings.perViewerCap) return Outcome.refused("capReached", "viewers");
        }
        if (s.modId != null && countForMod(s.modId) >= settings.perModCap) return Outcome.refused("capReached", "owner");

        int drawX = s.pos.x, drawZ = s.pos.z;
        if (s.vague) {
            int[] off = vagueOffset(s.owner, s.label, s.radius);
            drawX += off[0];
            drawZ += off[1];
        }
        String id = "hm:" + s.owner + ":" + next++;
        List<String> players = new ArrayList<>();
        for (String p : s.players) {
            if (!players.contains(p)) players.add(p);
        }
        Marker m = new Marker(id, s.owner, s.modId, s.pos, s.label, icon, s.vague, s.vague ? s.radius : 0, drawX, drawZ,
            players, s.ops, s.all, s.expires, s.source, now);
        markers.put(id, m);
        return Outcome.ok(id);
    }

    /**
     * A vague marker's offset from the true spot: chosen from the owner and label (so it's the same every time),
     * at a distance from max(2, radius/4) to radius/2. The true spot is never shown, and stays inside a circle of
     * the radius drawn around the offset point.
     */
    public static int[] vagueOffset(String owner, String label, int radius) {
        XorShift32 r = new XorShift32(Hash64.of(owner + "\n" + label));
        int lo = Math.max(2, radius / 4), hi = Math.max(lo, radius / 2);
        long lo2 = (long) lo * lo, hi2 = (long) hi * hi;
        for (int tries = 0; tries < 256; tries++) {
            int dx = r.below(2 * hi + 1) - hi;
            int dz = r.below(2 * hi + 1) - hi;
            long d2 = (long) dx * dx + (long) dz * dz;
            if (d2 >= lo2 && d2 <= hi2) return new int[] {dx, dz};
        }
        return new int[] {lo, 0};
    }

    private int countForViewer(String player) {
        long now = clock.nowMillis();
        int n = 0;
        for (Marker m : markers.values()) {
            if (!m.expiredAt(now) && m.players.contains(player)) n++;
        }
        return n;
    }

    private int countForMod(String modId) {
        long now = clock.nowMillis();
        int n = 0;
        for (Marker m : markers.values()) {
            if (!m.expiredAt(now) && modId.equals(m.modId)) n++;
        }
        return n;
    }

    public Marker get(String id) {
        return markers.get(id);
    }

    public boolean remove(String id) {
        return markers.remove(id) != null;
    }

    /** Removes every marker whose owner matches the prefix (whole segments); returns the count. */
    public int removeByOwner(String prefix) {
        List<String> gone = new ArrayList<>();
        for (Marker m : markers.values()) {
            if (Owners.covers(m.owner, prefix)) gone.add(m.id);
        }
        for (String id : gone) markers.remove(id);
        return gone.size();
    }

    /** Live markers whose owner matches the prefix, in insertion order. */
    public List<Marker> listByOwner(String prefix) {
        long now = clock.nowMillis();
        List<Marker> out = new ArrayList<>();
        for (Marker m : markers.values()) {
            if (!m.expiredAt(now) && Owners.covers(m.owner, prefix)) out.add(m);
        }
        return out;
    }

    /** Every live marker, in insertion order. */
    public List<Marker> all() {
        long now = clock.nowMillis();
        List<Marker> out = new ArrayList<>();
        for (Marker m : markers.values()) {
            if (!m.expiredAt(now)) out.add(m);
        }
        return out;
    }

    /**
     * What the map shows one player in one world: live markers they may see, without those of mods that aren't
     * loaded, and without mod markers when the operator switched them off.
     */
    public List<Marker> drawFor(String world, String player, boolean isOp) {
        long now = clock.nowMillis();
        List<Marker> out = new ArrayList<>();
        for (Marker m : markers.values()) {
            if (m.expiredAt(now) || !m.pos.world.equals(world) || !m.seenBy(player, isOp)) continue;
            if (m.modId != null) {
                if (settings.modMarkersOff) continue;
                if (loadedMods != null && !loadedMods.contains(m.modId)) continue;
            }
            out.add(m);
        }
        return out;
    }

    /** Drops expired markers; returns how many. */
    public int expire() {
        long now = clock.nowMillis();
        List<String> gone = new ArrayList<>();
        for (Marker m : markers.values()) {
            if (m.expiredAt(now)) gone.add(m.id);
        }
        for (String id : gone) markers.remove(id);
        return gone.size();
    }

    public int size() {
        return markers.size();
    }

    // ---------------------------------------------------------------------------------------------------
    // markers.json
    // ---------------------------------------------------------------------------------------------------

    public String toJson() {
        return toJson(null);
    }

    /**
     * The book as JSON, only the markers in {@code world} when it isn't null (design V1.0 §6: each world keeps its
     * own {@code markers.json}). {@code next} is always the book's, so ids are never reused across worlds.
     */
    public String toJson(String world) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schema", (long) SCHEMA);
        root.put("next", next);
        List<Object> list = new ArrayList<>();
        for (Marker m : markers.values()) {
            if (world == null || world.equals(m.pos.world)) list.add(markerJson(m, true));
        }
        root.put("markers", list);
        return Json.pretty(root);
    }

    /** The worlds that have markers, in name order. */
    public List<String> worlds() {
        java.util.TreeSet<String> w = new java.util.TreeSet<>();
        for (Marker m : markers.values()) w.add(m.pos.world);
        return new ArrayList<>(w);
    }

    /**
     * Adds the markers of another file of this book (a world's {@code markers.json}) that it doesn't hold yet, and
     * raises {@code next} to the file's if that's higher. Returns how many were added.
     */
    public int merge(String text) {
        MarkerBook other = fromJson(text, clock, settings);
        int n = 0;
        for (Marker m : other.markers.values()) {
            if (markers.containsKey(m.id)) continue;
            markers.put(m.id, m);
            n++;
        }
        if (other.next > next) next = other.next;
        return n;
    }

    /** One marker as JSON: the contract's MarkerInfo fields, plus the book's own when {@code full}. */
    public static Map<String, Object> markerJson(Marker m, boolean full) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", m.id);
        o.put("owner", m.owner);
        o.put("viewers", viewersJson(m));
        o.put("pos", m.pos.toJson());
        o.put("label", m.label);
        o.put("icon", m.icon);
        o.put("shape", m.vague ? "vague" : "exact");
        if (m.vague) o.put("radius", (long) m.radius);
        if (m.expires != 0) o.put("expires", m.expires);
        if (full) {
            if (m.modId != null) o.put("mod", m.modId);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("x", (long) m.drawX);
            d.put("z", (long) m.drawZ);
            o.put("draw", d);
            o.put("source", m.source);
            o.put("created", m.created);
        }
        return o;
    }

    /** {@code "all"}, {@code "ops"}, or a list of player ids (contract §1.3). */
    public static Object viewersJson(Marker m) {
        if (m.all) return "all";
        if (m.ops && m.players.isEmpty()) return "ops";
        List<Object> l = new ArrayList<>(m.players);
        if (m.ops) l.add("ops");
        return l;
    }

    /** Reads a book saved by {@link #toJson}. Entries that don't read are skipped, never fatal. */
    public static MarkerBook fromJson(String text, Clock clock, Settings settings) {
        MarkerBook b = new MarkerBook(clock, settings);
        Map<String, Object> root = Json.parseObject(text);
        b.next = Math.max(1, Json.num(root, "next", 1));
        List<Object> list = Json.arr(root.get("markers"));
        if (list == null) return b;
        for (Object e : list) {
            Map<String, Object> o = Json.obj(e);
            if (o == null) continue;
            String id = Json.str(o, "id", null), owner = Json.str(o, "owner", null);
            WorldPos pos = WorldPos.fromJson(o.get("pos"));
            if (id == null || owner == null || pos == null) continue;
            List<String> players = new ArrayList<>();
            boolean ops = false, all = false;
            Object v = o.get("viewers");
            if ("all".equals(v)) all = true;
            else if ("ops".equals(v)) ops = true;
            else if (Json.arr(v) != null) {
                for (Object p : Json.arr(v)) {
                    if ("ops".equals(p)) ops = true;
                    else if (p instanceof String) players.add((String) p);
                }
            }
            boolean vague = "vague".equals(Json.str(o, "shape", "exact"));
            Map<String, Object> d = Json.obj(o.get("draw"));
            int dx = d == null ? pos.x : (int) Json.num(d, "x", pos.x);
            int dz = d == null ? pos.z : (int) Json.num(d, "z", pos.z);
            Marker m = new Marker(id, owner, Json.str(o, "mod", null), pos, Json.str(o, "label", ""), Json.str(o, "icon", "poi"),
                vague, (int) Json.num(o, "radius", 0), dx, dz, players, ops, all, Json.num(o, "expires", 0),
                Json.str(o, "source", "api"), Json.num(o, "created", 0));
            b.markers.put(id, m);
        }
        return b;
    }
}
