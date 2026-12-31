package halsmapper.core.landmarks;

import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.prefab.Families;
import halsmapper.core.prefab.MatchJob;
import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.prefab.SignatureSet;
import halsmapper.core.survey.AreaJob;
import halsmapper.core.survey.Survey;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One round of landmark finding in a world (V1.1 §2.9.7), on the survey's slow tick: around each player, the survey's
 * network and the prefabs recognised there become candidates for the world's {@link LandmarkBook}; then each player's
 * view is checked for landmarks they haven't seen. A few unmatched chunks near players are matched each round, so prefab
 * landmarks appear as players explore without a burst of work.
 */
public final class LandmarkJob implements halsmapper.core.work.LockedInParts {
    /** Blocks around a player whose places are candidates. */
    public static final int AROUND = 128;
    /** Blocks around a player whose chunks are matched for prefabs, a few a round. */
    public static final int MATCH_AROUND = 64;
    public static final int MATCH_PER_ROUND = 4;
    /** A landmark this near, with a clear line to it, is seen (§2.9.7); inside its bounds always. */
    public static final int SEE = 32;

    /** Port: what the game knows. On the world's thread. */
    public interface Port {
        /** A chunk's prefab hits, or null when it's never been matched. */
        List<PrefabHit> hits(int cx, int cz);

        void storeHits(int cx, int cz, List<PrefabHit> hits);

        /** Can this cell be seen from that one (the game's own line test, or {@code Sight}'s)? */
        boolean clear(Pos eye, Pos to);

        /** A player saw a landmark for the first time. */
        void seen(String player, Landmark l);
    }

    private final String world;
    private final ChunkSource src;
    private final Survey survey;
    private final SignatureSet signatures;
    private final Families families;
    private final Candidates.Rules rules;
    private final Lang lang;
    private final LandmarkBook book;
    private final Port port;
    private final LandmarkBook.Changes changes;
    private final List<String> players;
    private final List<Pos> eyes;
    private final List<Candidate> extra;
    private final long now;

    private int at;
    private int stage;
    private AreaJob area;
    private MatchJob matching;
    private WorldView view;
    private int[] matchingChunk;
    private int matched;
    /** The round's candidates and prefab hits as they're gathered, and the chunk to gather from next. */
    private List<Candidate> found;
    private List<PrefabHit> hits;
    private int hitChunk;
    private LandmarkBook.Considering considering;
    /** The landmarks to look for, and how many are done. */
    private List<Landmark> near;
    private int looked;

    /** {@code players} and {@code eyes} side by side; {@code extra}: candidates from elsewhere (the generator's unique prefabs). */
    public LandmarkJob(String world, ChunkSource src, Survey survey, SignatureSet signatures, Families families, Candidates.Rules rules,
                       Lang lang, LandmarkBook book, Port port, LandmarkBook.Changes changes, List<String> players, List<Pos> eyes,
                       List<Candidate> extra, long now) {
        this.world = world;
        this.src = src;
        this.survey = survey;
        this.signatures = signatures;
        this.families = families;
        this.rules = rules;
        this.lang = lang;
        this.book = book;
        this.port = port;
        this.changes = changes;
        this.players = players;
        this.eyes = eyes;
        this.extra = extra;
        this.now = now;
    }

    /** Diagnostics: the longest time each part of a step took. */
    private final halsmapper.core.work.PartTimes parts = new halsmapper.core.work.PartTimes("match", "area", "network", "gather", "consider", "look");

    /** The longest time each part of a step took, for diagnostics. */
    public String timings() {
        return parts.toString();
    }

    @Override
    public Supplier<Object> computation() {
        if (area != null) return area.computation();
        return matching == null ? null : matching.computation();
    }

    @Override
    public Status step(Slice slice) {
        return step(slice, HELD);
    }

    /** Under the lock but for what the area's survey does without it (reading the world). */
    @Override
    public Status step(Slice slice, Guard lock) {
        while (true) {
            Status s = lock.under(() -> guarded(slice));
            if (s != null) return s;
            long t = slice.microsLeft();
            Status a = area.step(slice, lock);
            parts.note(1, t, slice);
            if (a == Status.CONTINUE || a == Status.COMPUTE) return a;
            stage = 2;
            if (slice.expired()) return Status.CONTINUE;
        }
    }

    /** A step's own work: its status, or null when {@link #area} is to go on. */
    private Status guarded(Slice slice) {
        while (at < eyes.size()) {
            Pos eye = eyes.get(at);
            int size = src.sectionSize(), began = stage;
            long t = slice.microsLeft();
            switch (stage) {
                case 0: {
                    // A few chunks near the player that were never matched.
                    if (signatures == null || matched >= MATCH_PER_ROUND) {
                        stage = 1;
                        break;
                    }
                    if (matching == null) {
                        int[] next = unmatched(eye, size);
                        if (next == null) {
                            stage = 1;
                            break;
                        }
                        if (view == null) {
                            view = new WorldView(src);
                            view.reuseBuffers(true);
                        }
                        matchingChunk = next;
                        matching = new MatchJob(view, signatures, 0, next[0], next[0], src.minSection(), src.maxSection(), next[1], next[1]);
                    }
                    Status s = matching.step(slice);
                    parts.note(0, t, slice);
                    if (s != Status.DONE) return s;
                    port.storeHits(matchingChunk[0], matchingChunk[1], matching.result());
                    matching = null;
                    view.clear();
                    matched++;
                    break;
                }
                case 1: {
                    if (survey == null) {
                        stage = 2;
                        break;
                    }
                    if (area == null) area = AreaJob.around(survey, eye.x, eye.z, AROUND, null);
                    return null;
                }
                case 2: {
                    found = new ArrayList<>();
                    hits = new ArrayList<>();
                    hitChunk = 0;
                    if (area != null && area.network() != null) found.addAll(Candidates.fromNetwork(area.network(), world));
                    area = null;
                    stage = 3;
                    break;
                }
                case 3: {
                    // A chunk's prefabs at a time.
                    int r = AROUND / size + 1, wide = 2 * r + 1;
                    if (hitChunk < wide * wide) {
                        List<PrefabHit> h = port.hits(Math.floorDiv(eye.x, size) - r + hitChunk % wide, Math.floorDiv(eye.z, size) - r + hitChunk / wide);
                        hitChunk++;
                        if (h != null) {
                            hits.addAll(h);
                            found.addAll(Candidates.fromPrefabs(h, world, lang, families, rules == null ? null : rules.always));
                        }
                        break;
                    }
                    List<Candidate> cs = found;
                    if (rules != null) cs.addAll(rules.candidates(hits, world, eye.x - AROUND, eye.z - AROUND, eye.x + AROUND, eye.z + AROUND));
                    for (Candidate c : extra) {
                        long dx = c.pos.x - eye.x, dz = c.pos.z - eye.z;
                        if (dx * dx + dz * dz <= (long) LandmarkBook.SPACING[3] * LandmarkBook.SPACING[3] * 4) cs.add(c);
                    }
                    considering = book.considering(cs, now, changes);
                    found = null;
                    hits = null;
                    stage = 4;
                    break;
                }
                case 4: {
                    if (!considering.step()) break;
                    considering = null;
                    near = book.near(eye, LandmarkBook.SPACING[3], 2);
                    looked = 0;
                    stage = 5;
                    break;
                }
                default: {
                    if (looked < near.size()) {
                        look(players.get(at), eye, near.get(looked++));
                        break;
                    }
                    near = null;
                    stage = 0;
                    at++;
                }
            }
            parts.note(began, t, slice);
            // Between any two grains: a round never runs far past its slice, nor holds the lock for it.
            if (at < eyes.size() && slice.expired()) return Status.CONTINUE;
        }
        return Status.DONE;
    }

    private int[] unmatched(Pos eye, int size) {
        int r = MATCH_AROUND / size, cx0 = Math.floorDiv(eye.x, size), cz0 = Math.floorDiv(eye.z, size);
        int[] best = null;
        long bestD = Long.MAX_VALUE;
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                int cx = cx0 + dx, cz = cz0 + dz;
                if (!src.isLoaded(cx, cz) || port.hits(cx, cz) != null) continue;
                long d = (long) dx * dx + (long) dz * dz;
                if (d < bestD) {
                    bestD = d;
                    best = new int[] {cx, cz};
                }
            }
        }
        return best;
    }

    /** A landmark of level 2 or more the player is in, or near with a clear line to: the first sighting is told. */
    private void look(String player, Pos eye, Landmark l) {
        if (l.destroyed || book.hasSeen(player, l.id)) return;
        // In it, or standing on it (a roof, a village's ground: hm-1-1 s1.2), or near with a clear line to its middle or
        // its top. A prefab's origin and middle are often in a wall or under the ground.
        boolean in = on(l, eye);
        boolean close = away2(l, eye) <= (long) SEE * SEE && (port.clear(eye, centre(l)) || port.clear(eye, top(l)));
        if ((in || close) && book.see(player, l.id)) port.seen(player, l);
    }

    /** In its bounds, or over them with up to {@link #ABOVE} blocks of give (standing on its roof). */
    static boolean on(Landmark l, Pos p) {
        if (l.bounds.isEmpty()) return LandmarkBook.inside(l, p);
        halsmapper.core.geom.Box b = l.bounds;
        return p.x >= b.minX && p.x <= b.maxX && p.z >= b.minZ && p.z <= b.maxZ && p.y >= b.minY && p.y <= b.maxY + ABOVE;
    }

    static final int ABOVE = 4;

    /** From a position to the nearest point of its bounds (its position when it has none), squared. */
    static long away2(Landmark l, Pos p) {
        if (l.bounds.isEmpty()) return l.pos.dist2(p);
        halsmapper.core.geom.Box b = l.bounds;
        long dx = Math.max(0, Math.max(b.minX - p.x, p.x - b.maxX)), dy = Math.max(0, Math.max(b.minY - p.y, p.y - b.maxY));
        long dz = Math.max(0, Math.max(b.minZ - p.z, p.z - b.maxZ));
        return dx * dx + dy * dy + dz * dz;
    }

    /** Just over the middle of its top. */
    private static Pos top(Landmark l) {
        if (l.bounds.isEmpty()) return l.pos.offset(0, 2, 0);
        return new Pos((l.bounds.minX + l.bounds.maxX) / 2, l.bounds.maxY + 1, (l.bounds.minZ + l.bounds.maxZ) / 2);
    }

    private static Pos centre(Landmark l) {
        if (l.bounds.isEmpty()) return l.pos.offset(0, 1, 0);
        return new Pos((l.bounds.minX + l.bounds.maxX) / 2, (l.bounds.minY + l.bounds.maxY) / 2, (l.bounds.minZ + l.bounds.maxZ) / 2);
    }

    /** What a landmark is, for KnowItAll's subject provider and the events: plain values. */
    public static Map<String, Object> facts(Landmark l, Lang lang) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("kind", l.kind);
        m.put("Hledjolf:HalsMapper/level", (long) l.level);
        Landmark.Name n = l.name();
        if (n != null) {
            m.put("name", LandmarkBook.words(n, lang));
            m.put("nameKey", "halsmapper.name.described");
        }
        // The whole described-name history, in KnowItAll 1.3's form (KIA-D040): older KnowItAll builds ignore it.
        List<Object> names = new ArrayList<>();
        for (Landmark.Name x : l.names) {
            Map<String, Object> e = new java.util.LinkedHashMap<>();
            e.put("id", x.id);
            e.put("name", LandmarkBook.words(x, lang));
            e.put("source", "described");
            e.put("by", "Hledjolf:HalsMapper");
            e.put("from", x.from);
            if (x.until > 0) e.put("until", x.until);
            if (x.supersededBy != null) e.put("supersededBy", x.supersededBy);
            if (x.why != null) e.put("why", x.why);
            if (x.refersTo != null) e.put("refersTo", new ArrayList<Object>(List.of("place:Hledjolf:HalsMapper/" + x.refersTo)));
            names.add(e);
        }
        if (!names.isEmpty()) m.put("names", names);
        Map<String, Object> pos = new java.util.LinkedHashMap<>();
        pos.put("x", (long) l.pos.x);
        pos.put("y", (long) l.pos.y);
        pos.put("z", (long) l.pos.z);
        m.put("position", pos);
        return m;
    }
}
