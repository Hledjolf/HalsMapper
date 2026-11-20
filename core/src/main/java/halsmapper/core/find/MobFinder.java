package halsmapper.core.find;

import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * MobFinder (design V1.0 §3): live, not cached. Rows group by role with a count and the nearest one.
 * {@code what} is {@code any}, a role, a family, or a word of the role. The radius is the query's, capped at
 * the server's view distance (the caller passes it). The page refreshes it every 2 s by calling again.
 */
public final class MobFinder {
    private MobFinder() {}

    public static List<FinderRow> find(FinderQuery q, EntitySource src, int maxRadiusBlocks, int sectionSize, Lang lang) {
        int radius = Math.min(q.radiusChunks * sectionSize, maxRadiusBlocks);
        TreeMap<String, List<Pos>> byRole = new TreeMap<>();
        for (EntitySource.Sighting s : src.mobs(q.centre, radius)) {
            if (s.pos.dist2(q.centre) > (long) radius * radius) continue;
            if (!matches(q.what, s)) continue;
            byRole.computeIfAbsent(s.role, k -> new ArrayList<>()).add(s.pos);
        }
        List<FinderRow> rows = new ArrayList<>();
        for (Map.Entry<String, List<Pos>> e : byRole.entrySet()) {
            Pos nearest = null;
            for (Pos p : e.getValue()) {
                if (nearest == null || p.dist2(q.centre) < nearest.dist2(q.centre)
                    || (p.dist2(q.centre) == nearest.dist2(q.centre) && p.compareTo(nearest) < 0)) nearest = p;
            }
            int n = e.getValue().size();
            String label = lang.get("find.mob", "role", Names.readable(e.getKey()), "n", n);
            rows.add(FinderRow.of(q, sectionSize, lang, e.getKey(), label, nearest, n, false));
        }
        Collections.sort(rows);
        return rows;
    }

    private static boolean matches(String what, EntitySource.Sighting s) {
        if (Match.any(what) || what.equals(s.role) || what.equals(s.family)) return true;
        return Match.word(what, s.role);
    }
}
