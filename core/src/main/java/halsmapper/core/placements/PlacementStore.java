package halsmapper.core.placements;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One world's placements (V1.1 §2.9.11 d): every one the generator was asked about, scenery included, by key; each chunk's
 * list; and which chunks have been asked. A placement crossing chunk edges is kept once and listed under every chunk that
 * reported it. Kept under a key (the seed, the game's version, the generator's data): ground asked under another key is
 * forgotten. Thread-safe; every method locks the store briefly.
 */
public final class PlacementStore {
    public static final String HEADER = "halsmapper.placements 1";

    private final String key;
    private final int chunkShift;
    private final Map<String, Placement> byKey = new LinkedHashMap<>();
    private final Map<Long, List<Placement>> byChunk = new HashMap<>();
    private final Set<Long> asked = new HashSet<>();
    /** Children another chunk reported under a different parent (§2.9.11 b asks Code to confirm there are none). */
    private int parentDiffers;
    private int changes;
    /** Each group's members, oldest group first (§2.9.11 f, {@code group}). */
    private final Map<String, List<Placement>> groups = new LinkedHashMap<>();
    /** Members whose group's id changed, or whose group grew from one: to be registered again. */
    private final Set<Placement> regrouped = Collections.newSetFromMap(new IdentityHashMap<>());
    /** Grouped pieces under every chunk their box covers, to find what touches a new piece. Not saved. */
    private final Map<Long, List<Placement>> grouped = new HashMap<>();

    /** @param chunkShift a chunk's width as a power of two (5 for 32 blocks) */
    public PlacementStore(String key, int chunkShift) {
        this.key = key;
        this.chunkShift = chunkShift;
    }

    public String key() {
        return key;
    }

    public static long pack(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    public int chunkOf(int block) {
        return block >> chunkShift;
    }

    /**
     * A chunk's answer, each placement after its parent. Returns the placements as kept: one already kept is the same
     * object, and a parent is the kept one.
     */
    public synchronized List<Placement> answer(int cx, int cz, List<Placement> found) {
        long c = pack(cx, cz);
        Map<Placement, Placement> kept = new IdentityHashMap<>();
        List<Placement> out = new ArrayList<>(found.size());
        List<Placement> list = byChunk.computeIfAbsent(c, k -> new ArrayList<>());
        Set<Placement> listed = Collections.newSetFromMap(new IdentityHashMap<>());
        listed.addAll(list);
        List<Placement> fresh = new ArrayList<>();
        for (Placement p : found) {
            boolean had = byKey.containsKey(p.key());
            Placement k = keep(p, kept);
            out.add(k);
            if (listed.add(k)) list.add(k);
            if (!had) fresh.add(k);
        }
        asked.add(c);
        for (Placement k : fresh) if (k.groupedKind() && k.group == null) join(k);
        changes++;
        return out;
    }

    private Placement keep(Placement p, Map<Placement, Placement> kept) {
        Placement done = kept.get(p);
        if (done != null) return done;
        Placement parent = p.parent == null ? null : keep(p.parent, kept);
        Placement k = byKey.get(p.key());
        if (k == null) {
            k = parent == p.parent ? p : new Placement(p.prefab, p.origin, p.yaw, p.bounds, p.fitted, p.originHeight, parent);
            byKey.put(k.key(), k);
        } else if (!sameKey(k.parent, parent)) {
            parentDiffers++;
        }
        kept.put(p, k);
        return k;
    }

    /**
     * Puts a top piece in a group: a new one of its own when nothing touches it; else the oldest group it touches, and
     * every younger group it touches joins that one (their members are to be registered again).
     */
    private void join(Placement p) {
        java.util.TreeSet<String> touching = new java.util.TreeSet<>((a, b) -> Integer.compare(age(a), age(b)));
        Box x = p.bounds;
        int g = Placement.GAP + 1;
        // By the chunks each grouped piece's box covers, not the chunks that have reported it so far: a long piece
        // reported by one chunk can touch a piece reported by a chunk its box reaches but that hasn't been asked yet.
        for (int cx = chunkOf(x.minX - g); cx <= chunkOf(x.maxX + g); cx++)
            for (int cz = chunkOf(x.minZ - g); cz <= chunkOf(x.maxZ + g); cz++) {
                List<Placement> l = grouped.get(pack(cx, cz));
                if (l == null) continue;
                for (Placement o : l) if (o != p && o.group != null && o.touches(p)) touching.add(o.group);
            }
        if (p.group != null) touching.add(p.group);
        else index(p);
        if (touching.isEmpty()) {
            p.group = p.key();
            List<Placement> one = new ArrayList<>();
            one.add(p);
            groups.put(p.group, one);
            return;
        }
        String oldest = touching.first();
        List<Placement> into = groups.get(oldest);
        if (p.group == null) {
            if (into.size() == 1) regrouped.add(into.get(0));
            p.group = oldest;
            into.add(p);
        } else if (touching.size() > 1 && into.size() == 1) {
            regrouped.add(into.get(0));
        }
        for (String younger : touching) {
            if (younger.equals(oldest)) continue;
            for (Placement m : groups.remove(younger)) {
                m.group = oldest;
                into.add(m);
                regrouped.add(m);
            }
        }
    }

    /** Lists a grouped piece under every chunk its box covers. */
    private void index(Placement p) {
        Box x = p.bounds;
        for (int cx = chunkOf(x.minX); cx <= chunkOf(x.maxX); cx++)
            for (int cz = chunkOf(x.minZ); cz <= chunkOf(x.maxZ); cz++)
                grouped.computeIfAbsent(pack(cx, cz), k -> new ArrayList<>()).add(p);
    }

    private int age(String group) {
        int i = 0;
        for (String g : groups.keySet()) {
            if (g.equals(group)) return i;
            i++;
        }
        return i;
    }

    /** The members of a placement's group; one or none when it's alone or not of a grouped kind. */
    public synchronized List<Placement> group(Placement p) {
        List<Placement> l = p.group == null ? null : groups.get(p.group);
        return l == null ? List.of() : List.copyOf(l);
    }

    /** The members to be registered again since last asked (their group changed, or grew from one), and forgets them. */
    public synchronized List<Placement> regrouped() {
        List<Placement> out = new ArrayList<>(regrouped);
        regrouped.clear();
        return out;
    }

    private static boolean sameKey(Placement a, Placement b) {
        return a == null ? b == null : b != null && a.key().equals(b.key());
    }

    public synchronized boolean asked(int cx, int cz) {
        return asked.contains(pack(cx, cz));
    }

    /** Its chunk and the 8 around it have been asked about (contract, "Coverage"). */
    public synchronized boolean covered(int x, int z) {
        int cx = chunkOf(x), cz = chunkOf(z);
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) if (!asked.contains(pack(cx + dx, cz + dz))) return false;
        return true;
    }

    /** What has any part in a chunk; empty when not asked or nothing there. */
    public synchronized List<Placement> in(int cx, int cz) {
        List<Placement> l = byChunk.get(pack(cx, cz));
        return l == null ? List.of() : List.copyOf(l);
    }

    /** The chunks a radius around a column touches that haven't been asked, nearest first. */
    public synchronized List<int[]> missing(int x, int z, int radius) {
        List<int[]> out = new ArrayList<>();
        int cx = chunkOf(x), cz = chunkOf(z), r = chunkOf(Math.max(0, radius)) + 1;
        for (int ring = 0; ring <= r; ring++) for (int dx = -ring; dx <= ring; dx++) for (int dz = -ring; dz <= ring; dz++) {
            if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
            int qx = cx + dx, qz = cz + dz;
            if (!touches(qx, qz, x, z, radius) || asked.contains(pack(qx, qz))) continue;
            out.add(new int[] {qx, qz});
        }
        return out;
    }

    private boolean touches(int cx, int cz, int x, int z, int radius) {
        int size = 1 << chunkShift;
        long dx = Math.max(0, Math.max((long) (cx << chunkShift) - x, (long) x - ((cx << chunkShift) + size - 1)));
        long dz = Math.max(0, Math.max((long) (cz << chunkShift) - z, (long) z - ((cz << chunkShift) + size - 1)));
        return dx * dx + dz * dz <= (long) radius * radius;
    }

    /**
     * Every placement within {@code radius} of a position (to the nearest point of its box), nearest first, then the
     * parents of those, even beyond the radius (contract §5c). From asked chunks only.
     */
    public synchronized List<Placement> near(Pos at, int radius) {
        long r2 = (long) radius * radius;
        Set<Placement> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Placement> in = new ArrayList<>();
        for (int cx = chunkOf(at.x - radius); cx <= chunkOf(at.x + radius); cx++)
            for (int cz = chunkOf(at.z - radius); cz <= chunkOf(at.z + radius); cz++) {
                List<Placement> l = byChunk.get(pack(cx, cz));
                if (l == null) continue;
                for (Placement p : l) if (p.away2(at.x, at.y, at.z) <= r2 && seen.add(p)) in.add(p);
            }
        in.sort((a, b) -> Long.compare(a.away2(at.x, at.y, at.z), b.away2(at.x, at.y, at.z)));
        List<Placement> out = new ArrayList<>(in);
        for (Placement p : in) for (Placement up = p.parent; up != null; up = up.parent) if (seen.add(up)) out.add(up);
        return out;
    }

    /** The smallest non-nature placement whose box holds the column (4 blocks of give up and down); null when none. */
    public synchronized Placement innermost(Pos at, int radius) {
        Placement best = null;
        for (Placement p : near(at, radius)) {
            if (Placement.scenery(p.prefab) || !p.holds(at.x, at.y, at.z, 4)) continue;
            if (best == null || p.footprint() < best.footprint()) best = p;
        }
        return best;
    }

    public synchronized Collection<Placement> all() {
        return List.copyOf(byKey.values());
    }

    public synchronized Placement get(String key) {
        return byKey.get(key);
    }

    public synchronized int size() {
        return byKey.size();
    }

    public synchronized int chunksAsked() {
        return asked.size();
    }

    public synchronized int parentDiffers() {
        return parentDiffers;
    }

    /** Counts up each time the store changes: a writer compares it with what it last saved. */
    public synchronized int changes() {
        return changes;
    }

    /** How often each non-scenery prefab was placed, by name, for those {@code named} doesn't hold. */
    public synchronized Map<String, Integer> unnamedCounts(Set<String> named) {
        Map<String, Integer> out = new TreeMap<>();
        for (Placement p : byKey.values()) if (!Placement.scenery(p.prefab) && !named.contains(p.prefab)) out.merge(p.prefab, 1, Integer::sum);
        return out;
    }

    // ------------------------------------------------------------------ saved form

    /**
     * Lines: the header, {@code key <key>}, {@code asked <cx>:<cz> ...}, then one {@code p} line a placement, parents
     * first: prefab, origin, yaw, box, fitted, origin height, the parent's line number among the {@code p} lines (-1 for
     * none), then its chunks.
     *
     * <p>The store is locked only to copy: which chunks were asked and the groups at once, then the chunks' lists a few at
     * a time. That's safe because an asked chunk's list doesn't change again; a chunk asked meanwhile is left for the next
     * save. Making the text took a third of a second on a lived-in world, and whoever needed the store waited for it.
     */
    public String write() {
        long[] cs;
        Map<String, List<Placement>> gs = new LinkedHashMap<>();
        synchronized (this) {
            cs = new long[asked.size()];
            int n = 0;
            for (long c : asked) cs[n++] = c;
            for (Map.Entry<String, List<Placement>> e : groups.entrySet()) gs.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        java.util.Arrays.sort(cs);
        StringBuilder b = new StringBuilder(HEADER).append('\n').append("key ").append(key).append('\n').append("asked");
        for (long c : cs) b.append(' ').append((int) (c >> 32)).append(':').append((int) c);
        b.append('\n');
        Map<Placement, List<Long>> chunks = new IdentityHashMap<>();
        List<Placement> order = new ArrayList<>();
        for (int from = 0; from < cs.length; from += COPY_CHUNKS) {
            int to = Math.min(cs.length, from + COPY_CHUNKS);
            List<List<Placement>> lists = new ArrayList<>(COPY_CHUNKS);
            synchronized (this) {
                for (int i = from; i < to; i++) lists.add(new ArrayList<>(byChunk.getOrDefault(cs[i], List.of())));
            }
            for (int i = from; i < to; i++)
                for (Placement p : lists.get(i - from)) chunks.computeIfAbsent(p, k -> {
                    order.add(k);
                    return new ArrayList<>();
                }).add(cs[i]);
        }
        Map<Placement, Integer> index = new IdentityHashMap<>();
        for (Placement p : order) line(b, p, index, chunks);
        // Groups, oldest first: each member's p-line number and the group's id.
        for (Map.Entry<String, List<Placement>> e : gs.entrySet())
            for (Placement p : e.getValue()) {
                Integer i = index.get(p);
                if (i != null) b.append("g ").append(i).append('\t').append(e.getKey()).append('\n');
            }
        return b.toString();
    }

    /** Chunks whose lists {@link #write} copies under the lock at a time. */
    static final int COPY_CHUNKS = 64;

    private void line(StringBuilder b, Placement p, Map<Placement, Integer> index, Map<Placement, List<Long>> chunks) {
        if (index.containsKey(p)) return;
        if (p.parent != null) line(b, p.parent, index, chunks);
        index.put(p, index.size());
        Box x = p.bounds;
        b.append("p ").append(p.prefab).append('\t').append(p.origin.x).append(' ').append(p.origin.y).append(' ').append(p.origin.z).append(' ').append(p.yaw)
            .append(' ').append(x.minX).append(' ').append(x.minY).append(' ').append(x.minZ).append(' ').append(x.maxX).append(' ').append(x.maxY).append(' ').append(x.maxZ)
            .append(' ').append(p.fitted ? 1 : 0).append(' ').append(p.originHeight).append(' ').append(p.parent == null ? -1 : index.get(p.parent)).append('\t');
        List<Long> cs = chunks.getOrDefault(p, List.of());
        for (int i = 0; i < cs.size(); i++) b.append(i == 0 ? "" : " ").append((int) (cs.get(i) >> 32)).append(':').append((int) (long) cs.get(i));
        b.append('\n');
    }

    /** Split at one character, keeping empty pieces (no regular expressions in core). */
    static String[] cut(String s, char at) {
        List<String> out = new ArrayList<>();
        int from = 0;
        for (int i = s.indexOf(at); i >= 0; i = s.indexOf(at, from)) {
            out.add(s.substring(from, i));
            from = i + 1;
        }
        out.add(s.substring(from));
        return out.toArray(new String[0]);
    }

    /** A saved store, or an empty one when the text is under another key, missing or unreadable. */
    public static PlacementStore read(String key, int chunkShift, String text) {
        PlacementStore s = new PlacementStore(key, chunkShift);
        if (text == null) return s;
        String[] lines = cut(text, '\n');
        if (lines.length < 3 || !lines[0].equals(HEADER) || !lines[1].equals("key " + key)) return s;
        try {
            List<Placement> order = new ArrayList<>();
            for (int i = 3; i < lines.length; i++) {
                String l = lines[i];
                if (l.startsWith("g ")) {
                    int tab = l.indexOf('\t');
                    Placement p = order.get(Integer.parseInt(l.substring(2, tab)));
                    p.group = l.substring(tab + 1);
                    s.groups.computeIfAbsent(p.group, k -> new ArrayList<>()).add(p);
                    continue;
                }
                if (!l.startsWith("p ")) continue;
                String[] parts = cut(l.substring(2), '\t');
                String[] n = cut(parts[1].trim(), ' ');
                int[] v = new int[n.length];
                for (int j = 0; j < n.length; j++) v[j] = Integer.parseInt(n[j]);
                Placement parent = v[12] < 0 ? null : order.get(v[12]);
                Placement p = new Placement(parts[0], new Pos(v[0], v[1], v[2]), v[3], new Box(v[4], v[5], v[6], v[7], v[8], v[9]), v[10] == 1, v[11], parent);
                order.add(p);
                s.byKey.put(p.key(), p);
                if (parts.length > 2 && !parts[2].isBlank()) for (String c : cut(parts[2].trim(), ' ')) {
                    int colon = c.indexOf(':');
                    s.byChunk.computeIfAbsent(pack(Integer.parseInt(c.substring(0, colon)), Integer.parseInt(c.substring(colon + 1))), k -> new ArrayList<>()).add(p);
                }
            }
            String a = lines[2];
            if (a.startsWith("asked")) for (String c : cut(a.substring(5).trim(), ' ')) {
                if (c.isEmpty()) continue;
                int colon = c.indexOf(':');
                s.asked.add(pack(Integer.parseInt(c.substring(0, colon)), Integer.parseInt(c.substring(colon + 1))));
            }
            // Kept before groups were (or under other patterns): grouped now, in the order they were found.
            for (Placement p : order) if (p.group != null) s.index(p);
            for (Placement p : order) if (p.group == null && p.groupedKind()) s.join(p);
            s.regrouped.clear();
            // Kept by a build that missed some touching pieces: groups that touch join, and are registered again.
            for (Placement p : order) if (p.group != null) s.join(p);
            return s;
        } catch (RuntimeException e) {
            return new PlacementStore(key, chunkShift);
        }
    }
}
