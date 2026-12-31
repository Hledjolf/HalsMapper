package halsmapper.core.landmarks;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;
import halsmapper.core.lang.Lang;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * One world's landmarks at levels 2 and 3 (V1.1 §2.9.7) with their described names (§2.9.7a), and who has seen which. Kept
 * in the world's folder, so a restart or a re-survey never renames or drops a place.
 *
 * <p><b>Choosing:</b> a candidate becomes a level-n landmark when no landmark of that level, and no better candidate the
 * book has heard of, is within the level's spacing. A landmark, once issued, stays (§2.9.7a: names are stable). So two
 * landmarks of a level are never closer than its spacing, and what's chosen depends on the candidates near it, not on the
 * whole world.
 */
public final class LandmarkBook {
    /** Spacing of levels 2 and 3, in blocks (§2.9.7: one per 96-128, one per 256 or more). */
    public static final int[] SPACING = {0, 32, 112, 256};
    /** A comparative is needed against a same-named place this near, per level (§2.9.7a). */
    public static final int[] SAME_NAME = {0, 0, 256, 512};
    /** Integrity under this makes a place ruined, and over {@link #WHOLE} whole again (5 points of hysteresis). */
    public static final int RUINED = 45, WHOLE = 55;
    /** A flooded floor: this share (percent) or more under fluid. */
    public static final int FLOODED = 30;
    /** Height over which two places are Upper and Lower (§2.9.7a). */
    static final int STACKED = 24;
    /** Two candidates this far apart in height or more never compete for a level (§2.9.7, HM-085). */
    public static final int HEIGHT = 24;

    /** What changed, for the adapter to pass on (KnowItAll, events). */
    public interface Changes {
        void issued(Landmark l);

        void renamed(Landmark l, Landmark.Name old);
    }

    private final TreeMap<String, Landmark> landmarks = new TreeMap<>();
    /** Every candidate heard of: its position and best score, so a better one nearby holds a level back. */
    private final Map<String, Candidate> heard = new HashMap<>();
    /** Per player id: the landmarks they've seen. */
    private final Map<String, TreeSet<String>> seen = new TreeMap<>();
    /** Per player id: what they've had, for conditions ({@code described}, {@code described:landmark:<id>}, ...). */
    private final Map<String, TreeSet<String>> had = new TreeMap<>();
    private boolean dirty;

    public Collection<Landmark> all() {
        return landmarks.values();
    }

    public Landmark get(String id) {
        return landmarks.get(id);
    }

    public boolean dirty() {
        return dirty;
    }

    /**
     * Whether a placement is this landmark's own: the same prefab, with its origin at the landmark's position or inside its
     * bounds (a landmark from a recorded placement has that placement's bounds), or named by the landmark's id: some prefabs'
     * origins lie just outside their own blocks.
     */
    public static boolean isPlacement(Landmark l, String prefab, Pos origin) {
        if (l.prefab == null || !l.prefab.equals(prefab) || origin == null) return false;
        if (l.id.endsWith("." + origin.x + "," + origin.y + "," + origin.z)) return true;
        return l.bounds.isEmpty() ? l.pos.equals(origin) : l.bounds.contains(origin.x, origin.y, origin.z);
    }

    /** Its placement is a Proscenium place now (V1.1 §2.9.11 e): keeps the locale, to be saved. */
    public void located(Landmark l, String locale) {
        l.locale = locale;
        dirty = true;
    }

    public void saved() {
        dirty = false;
    }

    // ---------------------------------------------------------------------------------------------------
    // Choosing
    // ---------------------------------------------------------------------------------------------------

    /** Takes in candidates found around somewhere, issues the ones that qualify, and updates the names of those issued. */
    public void consider(List<Candidate> found, long now, Changes out) {
        Considering c = considering(found, now, out);
        while (!c.step()) { }
    }

    /** {@link #consider} a candidate at a time, for a job: the book may change between two steps. */
    public Considering considering(List<Candidate> found, long now, Changes out) {
        return new Considering(found, now, out);
    }

    /** See {@link #considering}. */
    public final class Considering {
        private final List<Candidate> found;
        private final long now;
        private final Changes out;
        private List<Candidate> order;
        /** 4: taking candidates in; then the level being chosen. */
        private int level = 4;
        private int next;

        private Considering(List<Candidate> found, long now, Changes out) {
            this.found = new ArrayList<>(found);
            this.now = now;
            this.out = out;
        }

        /** One candidate; true when all are done. */
        public boolean step() {
            List<Candidate> list = level == 4 ? found : order;
            if (next < list.size()) {
                Candidate c = list.get(next++);
                if (level == 4) take(c, now, out);
                else choose(c, level, now, out);
                return false;
            }
            next = 0;
            if (--level < 2) return true;
            final int lv = level;
            order = new ArrayList<>(found);
            order.sort((a, b) -> {
                int s = Double.compare(b.scoreAt(lv), a.scoreAt(lv));
                return s != 0 ? s : a.id.compareTo(b.id);
            });
            return false;
        }
    }

    private void take(Candidate c, long now, Changes out) {
        Candidate before = heard.get(c.id);
        if (before == null || before.score < c.score) heard.put(c.id, c);
        Landmark l = landmarks.get(c.id);
        if (l != null) {
            if (l.underground == null && c.underground != null) {
                l.underground = c.underground;
                dirty = true;
            }
            if (l.always != c.always) {
                l.always = c.always;
                dirty = true;
            }
            restate(l, c, now, out);
        }
    }

    private void choose(Candidate c, int level, long now, Changes out) {
        if (c.maxLevel < level) return;
        Landmark l = landmarks.get(c.id);
        if (l != null && l.level >= level) return;
        if (!room(c, level)) return;
        if (l == null) {
            l = issue(c, level, now);
            out.issued(l);
        } else {
            l.level = level;
            dirty = true;
        }
    }

    /**
     * No landmark of this level within its spacing, and no better candidate heard of there. Only what's within the spacing
     * across, under {@link #HEIGHT} blocks apart in height and on the same side of the ground competes; an {@code always}
     * kind is a level-2 landmark whatever its neighbours, and holds nobody back (§2.9.7, HM-085).
     */
    private boolean room(Candidate c, int level) {
        if (c.always && level == 2) return true;
        long d2 = (long) SPACING[level] * SPACING[level];
        for (Landmark l : landmarks.values()) {
            if (l.level >= level && !l.destroyed && !l.always && !l.id.equals(c.id) && compete(l.pos, l.underground, c.pos, c.underground, d2)) return false;
        }
        for (Candidate o : heard.values()) {
            if (o == c || o.id.equals(c.id) || o.always || o.maxLevel < level || !compete(o.pos, o.underground, c.pos, c.underground, d2)) continue;
            double a = o.scoreAt(level), b = c.scoreAt(level);
            if (a > b || (a == b && o.id.compareTo(c.id) < 0)) {
                // A better one heard of, unless it's already been passed over for this level by something else.
                Landmark ol = landmarks.get(o.id);
                if (ol == null || ol.level >= level) return false;
            }
        }
        return true;
    }

    /** Within the spacing across, less than {@link #HEIGHT} apart in height, and not one under the ground and one over it. */
    static boolean compete(Pos a, Boolean underA, Pos b, Boolean underB, long spacing2) {
        if (underA != null && underB != null && !underA.equals(underB)) return false;
        return Math.abs(a.y - b.y) < HEIGHT && flat2(a, b) < spacing2;
    }

    private static long flat2(Pos a, Pos b) {
        long dx = a.x - b.x, dz = a.z - b.z;
        return dx * dx + dz * dz;
    }

    private Landmark issue(Candidate c, int level, long now) {
        Landmark l = new Landmark(c.id, c.kind, c.pos, c.score, level);
        if (!c.bounds.isEmpty()) {
            l.bounds.add(c.bounds.minX, c.bounds.minY, c.bounds.minZ);
            l.bounds.add(c.bounds.maxX, c.bounds.maxY, c.bounds.maxZ);
        }
        l.prefab = c.prefab;
        l.underground = c.underground;
        l.always = c.always;
        l.locale = c.locale;
        l.ruined = c.integrity < RUINED;
        l.flooded = c.flooded;
        String state = state(l);
        String[] comp = comparative(l, state, c.noun);
        l.names.add(new Landmark.Name("n1", comp[0], state, c.noun, comp[1], now));
        landmarks.put(l.id, l);
        dirty = true;
        return l;
    }

    private static String state(Landmark l) {
        return l.ruined ? "ruined" : l.flooded ? "flooded" : null;
    }

    /** A place's state can change (ruined, flooded): its name changes with it, keeping its comparative (§2.9.7a). */
    private void restate(Landmark l, Candidate c, long now, Changes out) {
        boolean ruined = l.ruined ? c.integrity <= WHOLE : c.integrity < RUINED;
        boolean flooded = c.flooded;
        if (ruined == l.ruined && flooded == l.flooded) return;
        String why = ruined && !l.ruined ? "ruined" : !ruined && l.ruined ? "restored" : flooded ? "flooded" : "drained";
        l.ruined = ruined;
        l.flooded = flooded;
        Landmark.Name old = l.name();
        Landmark.Name n = new Landmark.Name("n" + (l.names.size() + 1), old.comparative, state(l), old.noun, old.refersTo, now);
        old.supersededBy = n.id;
        old.why = why;
        old.until = now;
        l.names.add(n);
        dirty = true;
        out.renamed(l, old);
    }

    /**
     * {comparative, refersTo}: a word only when a place with the same phrase already has a name nearby, relative to the
     * nearest such place, and never chained (§2.9.7a).
     */
    private String[] comparative(Landmark l, String state, String noun) {
        String phrase = (state == null ? "" : state + " ") + noun;
        long d2 = (long) SAME_NAME[l.level] * SAME_NAME[l.level];
        Landmark near = null;
        long best = Long.MAX_VALUE;
        Set<String> used = new TreeSet<>();
        for (Landmark o : landmarks.values()) {
            Landmark.Name n = o.name();
            if (n == null || !n.phrase().equals(phrase)) continue;
            long d = flat2(o.pos, l.pos);
            if (d >= d2) continue;
            if (n.comparative == null && d < best) {
                near = o;
                best = d;
            }
        }
        if (near == null) return new String[] {null, null};
        for (Landmark o : landmarks.values()) {
            Landmark.Name n = o.name();
            if (n != null && near.id.equals(n.refersTo) && n.comparative != null) used.add(n.comparative);
        }
        int dx = l.pos.x - near.pos.x, dy = l.pos.y - near.pos.y, dz = l.pos.z - near.pos.z;
        double flat = Math.sqrt((double) dx * dx + (double) dz * dz);
        List<String> tries = new ArrayList<>();
        if (Math.abs(dy) > STACKED && Math.abs(dy) > flat / 2) tries.add(dy > 0 ? "upper" : "lower");
        String ew = dx >= 0 ? "east" : "west", ns = dz >= 0 ? "south" : "north";
        if (Math.abs(dx) >= Math.abs(dz)) {
            tries.add(ew);
            tries.add(ns);
        } else {
            tries.add(ns);
            tries.add(ew);
        }
        tries.add(ns + ew);
        tries.add("another");
        for (String w : tries) if (!used.contains(w)) return new String[] {w, near.id};
        return new String[] {"another", near.id};
    }

    /**
     * The set pieces standing in this world now, all of them: new ones are issued, one that's back stands again, and one
     * that's no longer there is {@link Landmark#destroyed} until it is.
     */
    public void standing(List<Candidate> there, long now, Changes out) {
        Set<String> ids = new TreeSet<>();
        for (Candidate c : there) {
            ids.add(c.id);
            Landmark l = landmarks.get(c.id);
            if (l == null) {
                heard.put(c.id, c);
                out.issued(issue(c, 2, now));
                continue;
            }
            if (l.destroyed || !java.util.Objects.equals(l.locale, c.locale)) {
                l.destroyed = false;
                l.locale = c.locale;
                dirty = true;
            }
        }
        for (Landmark l : landmarks.values()) if (l.kind.equals(Candidate.SET) && !ids.contains(l.id)) destroy(l.id);
    }

    /** A landmark is gone (its prefab broken up): kept, as past knowledge. */
    public boolean destroy(String id) {
        Landmark l = landmarks.get(id);
        if (l == null || l.destroyed) return false;
        l.destroyed = true;
        dirty = true;
        return true;
    }

    // ---------------------------------------------------------------------------------------------------
    // Words
    // ---------------------------------------------------------------------------------------------------

    /** "the East Trork camp", "a ruined crypt" without the article: "East Trork camp", "ruined crypt". */
    public static String words(Landmark.Name n, Lang lang) {
        String noun = noun(n.noun, lang);
        // "a ruined crypt", not "a ruined old crypt" (§2.9.7a).
        if (n.state != null && noun.startsWith("old ")) noun = noun.substring(4);
        String state = n.state == null ? "" : lang.get("landmark.state." + n.state) + " ";
        if (n.comparative == null) return state + noun;
        return lang.get("landmark.comparative", "word", lang.get("landmark.comparative." + n.comparative), "rest", state + noun);
    }

    /** A noun key's words, without any article the language file gives it. */
    public static String noun(String key, Lang lang) {
        String t = lang.has(key) ? lang.get(key) : key;
        for (String a : new String[] {"a ", "an ", "the ", "some "}) {
            if (t.startsWith(a)) return t.substring(a.length());
        }
        return t;
    }

    // ---------------------------------------------------------------------------------------------------
    // Seeing
    // ---------------------------------------------------------------------------------------------------

    /** Records that a player has seen a landmark; true the first time. */
    public boolean see(String player, String landmark) {
        boolean first = seen.computeIfAbsent(player, k -> new TreeSet<>()).add(landmark);
        if (first) dirty = true;
        return first;
    }

    /** Notes that a player has had something; true the first time. */
    public boolean had(String player, String what) {
        boolean first = had.computeIfAbsent(player, k -> new TreeSet<>()).add(what);
        if (first) dirty = true;
        return first;
    }

    public boolean has(String player, String what) {
        Set<String> s = had.get(player);
        return s != null && s.contains(what);
    }

    public boolean hasSeen(String player, String landmark) {
        Set<String> s = seen.get(player);
        return s != null && s.contains(landmark);
    }

    // ---------------------------------------------------------------------------------------------------
    // Storage
    // ---------------------------------------------------------------------------------------------------

    public String toJson() {
        return Json.write(copy());
    }

    /** The saved form as plain values of its own, to be made into text later, away from the lock. */
    public Map<String, Object> copy() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("schema", 1L);
        List<Object> ls = new ArrayList<>();
        for (Landmark l : landmarks.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", l.id);
            m.put("kind", l.kind);
            m.put("pos", list(l.pos));
            if (!l.bounds.isEmpty()) {
                m.put("min", list(l.bounds.min()));
                m.put("max", list(l.bounds.max()));
            }
            m.put("score", l.score);
            m.put("level", (long) l.level);
            if (l.prefab != null) m.put("prefab", l.prefab);
            if (l.underground != null) m.put("underground", l.underground);
            if (l.always) m.put("always", true);
            if (l.locale != null) m.put("locale", l.locale);
            m.put("ruined", l.ruined);
            m.put("flooded", l.flooded);
            m.put("destroyed", l.destroyed);
            List<Object> ns = new ArrayList<>();
            for (Landmark.Name n : l.names) {
                Map<String, Object> nm = new LinkedHashMap<>();
                nm.put("id", n.id);
                nm.put("comparative", n.comparative);
                nm.put("state", n.state);
                nm.put("noun", n.noun);
                nm.put("refersTo", n.refersTo);
                nm.put("from", n.from);
                nm.put("until", n.until);
                nm.put("supersededBy", n.supersededBy);
                nm.put("why", n.why);
                ns.add(nm);
            }
            m.put("names", ns);
            ls.add(m);
        }
        o.put("landmarks", ls);
        Map<String, Object> s = new LinkedHashMap<>();
        for (Map.Entry<String, TreeSet<String>> e : seen.entrySet()) s.put(e.getKey(), new ArrayList<Object>(e.getValue()));
        o.put("seen", s);
        Map<String, Object> h = new LinkedHashMap<>();
        for (Map.Entry<String, TreeSet<String>> e : had.entrySet()) h.put(e.getKey(), new ArrayList<Object>(e.getValue()));
        o.put("had", h);
        return o;
    }

    /**
     * Reads a saved book. Ids with a slash (up to 1.1.1) are read as they are now, and who has seen those landmarks is
     * begun again: KnowItAll never took the old ids, so the next sight is what puts them in Field Notes.
     */
    public static LandmarkBook fromJson(String text) {
        LandmarkBook b = new LandmarkBook();
        Map<String, Object> o = Json.parseObject(text);
        List<Object> ls = Json.arr(o.get("landmarks"));
        if (ls != null) {
            for (Object x : ls) {
                Map<String, Object> m = Json.obj(x);
                String id = Json.str(m, "id", null);
                if (id.indexOf('/') >= 0) b.dirty = true;
                Landmark l = new Landmark(Candidates.noSlash(id), Json.str(m, "kind", null), pos(m.get("pos")), ((Number) m.get("score")).doubleValue(),
                    (int) Json.num(m, "level", 2));
                if (m.get("min") != null) {
                    Pos a = pos(m.get("min")), z = pos(m.get("max"));
                    l.bounds.add(a.x, a.y, a.z);
                    l.bounds.add(z.x, z.y, z.z);
                }
                l.prefab = Json.str(m, "prefab", null);
                l.ruined = Json.bool(m, "ruined", false);
                l.flooded = Json.bool(m, "flooded", false);
                l.destroyed = Json.bool(m, "destroyed", false);
                l.underground = m.get("underground") instanceof Boolean ? (Boolean) m.get("underground") : null;
                l.always = Json.bool(m, "always", false);
                l.locale = Json.str(m, "locale", null);
                for (Object y : Json.arr(m.get("names"))) {
                    Map<String, Object> nm = Json.obj(y);
                    Landmark.Name n = new Landmark.Name(Json.str(nm, "id", null), Json.str(nm, "comparative", null), Json.str(nm, "state", null),
                        Json.str(nm, "noun", null), Candidates.noSlash(Json.str(nm, "refersTo", null)), Json.num(nm, "from", 0));
                    n.until = Json.num(nm, "until", 0);
                    n.supersededBy = Json.str(nm, "supersededBy", null);
                    n.why = Json.str(nm, "why", null);
                    l.names.add(n);
                }
                b.landmarks.put(l.id, l);
                // An issued landmark holds its place against candidates heard of later.
                Candidate c = new Candidate(l.id, l.kind, l.pos, l.score, l.level, l.name() == null ? "" : l.name().noun);
                c.underground = l.underground;
                c.always = l.always;
                b.heard.put(l.id, c);
            }
        }
        Map<String, Object> s = Json.obj(o.get("seen"));
        if (s != null) {
            for (Map.Entry<String, Object> e : s.entrySet()) {
                TreeSet<String> set = new TreeSet<>();
                for (Object x : Json.arr(e.getValue())) {
                    String id = (String) x;
                    Landmark l = b.landmarks.get(Candidates.noSlash(id));
                    // One Proscenium has a place for was always known by the place's subject.
                    if (id.indexOf('/') < 0 || l != null && l.locale != null) set.add(Candidates.noSlash(id));
                }
                b.seen.put(e.getKey(), set);
            }
        }
        Map<String, Object> h = Json.obj(o.get("had"));
        if (h != null) {
            for (Map.Entry<String, Object> e : h.entrySet()) {
                TreeSet<String> set = new TreeSet<>();
                for (Object x : Json.arr(e.getValue())) {
                    String what = (String) x;
                    // A sign of life's role may hold a slash of its own.
                    set.add(what.startsWith("seen:") || what.startsWith("described:landmark:") ? Candidates.noSlash(what) : what);
                }
                b.had.put(e.getKey(), set);
            }
        }
        return b;
    }

    private static List<Object> list(Pos p) {
        List<Object> l = new ArrayList<>();
        l.add((long) p.x);
        l.add((long) p.y);
        l.add((long) p.z);
        return l;
    }

    private static Pos pos(Object o) {
        List<Object> l = Json.arr(o);
        return new Pos(((Number) l.get(0)).intValue(), ((Number) l.get(1)).intValue(), ((Number) l.get(2)).intValue());
    }

    /** The landmarks within a flat distance, nearest first; destroyed ones left out. */
    public List<Landmark> near(Pos p, int radius, int minLevel) {
        List<Landmark> out = new ArrayList<>();
        long r2 = (long) radius * radius;
        for (Landmark l : landmarks.values()) {
            if (!l.destroyed && l.level >= minLevel && flat2(l.pos, p) <= r2) out.add(l);
        }
        out.sort((a, b) -> {
            int c = Long.compare(flat2(a.pos, p), flat2(b.pos, p));
            return c != 0 ? c : a.id.compareTo(b.id);
        });
        return out;
    }

    /** Whether a position is in a landmark's bounds. */
    public static boolean inside(Landmark l, Pos p) {
        Box b = l.bounds;
        return !b.isEmpty() && p.x >= b.minX && p.x <= b.maxX && p.y >= b.minY && p.y <= b.maxY && p.z >= b.minZ && p.z <= b.maxZ;
    }
}
