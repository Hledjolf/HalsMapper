package halsmapper.core.prefab;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/**
 * Tiers 1 and 2 (V1.0 §3.6), and combining all three tiers' hits.
 *
 * <ul>
 *   <li><b>Tier 1, entity fingerprints:</b> entities a prefab places carry an instance id
 *       ({@code FromPrefabInstance} on Hytale). Sightings sharing an id are one placement. Whether the id leads
 *       back to a prefab name is probe P7c; when it doesn't, the hit has no name until a tier 3 hit over the same
 *       place names it ({@link #combine}).</li>
 *   <li><b>Tier 2, generator records:</b> one-of-a-kind prefabs and cave-node prefabs the generator kept a record
 *       of (probes P7d, P3). Taken as they are.</li>
 * </ul>
 */
public final class Hits {
    private Hits() {}

    /** Anchor position, then name (nulls last), then rotation. */
    public static final Comparator<PrefabHit> ORDER = (a, b) -> {
        int c = a.anchor.compareTo(b.anchor);
        if (c != 0) return c;
        if (a.prefab == null || b.prefab == null) {
            if (a.prefab != null) return -1;
            if (b.prefab != null) return 1;
        } else {
            c = a.prefab.compareTo(b.prefab);
            if (c != 0) return c;
        }
        return Integer.compare(a.rotation, b.rotation);
    };

    /** One entity seen with a prefab instance id. {@code prefab} is null when the id doesn't name one. */
    public static final class Sighting {
        public final String instance;
        public final Pos pos;
        public final String prefab;

        public Sighting(String instance, Pos pos, String prefab) {
            this.instance = instance;
            this.pos = pos;
            this.prefab = prefab;
        }
    }

    /** A placement the generator recorded. */
    public static final class GeneratorRecord {
        public final String prefab;
        public final Pos origin;
        public final int rotation;
        public final Box bounds;

        public GeneratorRecord(String prefab, Pos origin, int rotation, Box bounds) {
            this.prefab = prefab;
            this.origin = origin;
            this.rotation = rotation;
            this.bounds = bounds;
        }
    }

    /**
     * Tier 1: groups sightings by instance id. Each group of at least {@code minEntities} becomes a hit whose
     * bounds hold every sighting and whose anchor is the bounds' minimum corner. Match is 100: the entities
     * say the placement happened, not how much of it is left.
     */
    public static List<PrefabHit> fromEntities(List<Sighting> sightings, int minEntities) {
        TreeMap<String, List<Sighting>> groups = new TreeMap<>();
        for (Sighting s : sightings) groups.computeIfAbsent(s.instance, k -> new ArrayList<>()).add(s);
        List<PrefabHit> out = new ArrayList<>();
        for (List<Sighting> g : groups.values()) {
            if (g.size() < minEntities) continue;
            Box b = new Box();
            String name = null;
            for (Sighting s : g) {
                b.add(s.pos.x, s.pos.y, s.pos.z);
                if (name == null && s.prefab != null) name = s.prefab;
            }
            out.add(new PrefabHit(name, name == null ? null : Families.familyOf(name), b.min(), 0, false, 100, b, 1));
        }
        out.sort(ORDER);
        return out;
    }

    /** Tier 2: generator records as hits. */
    public static List<PrefabHit> fromGenerator(List<GeneratorRecord> records) {
        List<PrefabHit> out = new ArrayList<>();
        for (GeneratorRecord r : records) {
            out.add(new PrefabHit(r.prefab, Families.familyOf(r.prefab), r.origin, r.rotation, false, 100, r.bounds, 2));
        }
        out.sort(ORDER);
        return out;
    }

    /**
     * All tiers together. A tier 3 hit that overlaps a tier 1 or 2 hit of the same prefab (by at least half the
     * smaller box) is dropped: the cheaper tier already found it. A nameless tier 1 hit takes the name of the
     * tier 3 hit that overlaps it most (that tier 3 hit is then dropped as a duplicate, its match kept on the
     * named hit). Nameless tier 1 hits nothing names are dropped: a finder can't report them.
     */
    public static List<PrefabHit> combine(List<PrefabHit> tier1, List<PrefabHit> tier2, List<PrefabHit> tier3) {
        List<PrefabHit> sure = new ArrayList<>(tier2);
        List<PrefabHit> rest = new ArrayList<>(tier3);
        rest.sort(ORDER);
        for (PrefabHit h : tier1) {
            if (h.prefab != null) {
                sure.add(h);
                continue;
            }
            PrefabHit best = null;
            long bestOverlap = 0;
            for (PrefabHit t : rest) {
                long o = overlap(h.bounds, t.bounds);
                if (o > bestOverlap) {
                    bestOverlap = o;
                    best = t;
                }
            }
            if (best == null) continue;
            rest.remove(best);
            Box bounds = new Box();
            bounds.add(h.bounds);
            bounds.add(best.bounds);
            sure.add(new PrefabHit(best.prefab, best.family, best.anchor, best.rotation, best.mirrored, best.match, bounds, 1, best.blocks));
        }
        List<PrefabHit> out = new ArrayList<>(sure);
        for (PrefabHit t : rest) {
            boolean dup = false;
            for (PrefabHit s : sure) {
                if (t.prefab.equals(s.prefab) && MatchJob.overlapsHalf(s.bounds, t.bounds)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) out.add(t);
        }
        out.sort(ORDER);
        return out;
    }

    private static long overlap(Box a, Box b) {
        long ox = Math.min(a.maxX, b.maxX) - Math.max(a.minX, b.minX) + 1;
        long oy = Math.min(a.maxY, b.maxY) - Math.max(a.minY, b.minY) + 1;
        long oz = Math.min(a.maxZ, b.maxZ) - Math.max(a.minZ, b.minZ) + 1;
        return ox <= 0 || oy <= 0 || oz <= 0 ? 0 : ox * oy * oz;
    }
}
