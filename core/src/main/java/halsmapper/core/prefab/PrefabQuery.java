package halsmapper.core.prefab;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;

/**
 * A prefab query (contract {@code halsmapper.places} §5, and the PrefabFinder's {@code what}). {@link #check}
 * names the first bad field, so the places layer can answer {@code badArgument} with it.
 */
public final class PrefabQuery {
    public static final int DEFAULT_RADIUS = 128;
    public static final int MAX_RADIUS = 512;
    public static final int DEFAULT_MIN_MATCH = 85;

    /**
     * Folder prefixes, as in the game's prefab names: {@code Npc/Kweebec}, {@code Dungeon/Goblin_Lair},
     * {@code Mineshaft}. A prefix matches a feature when it covers the feature's family or any piece's name.
     * The single entry {@code any} matches every enabled family (the PrefabFinder's {@code any}).
     */
    public final List<String> kinds = new ArrayList<>();
    public Pos near;
    public int radius = DEFAULT_RADIUS;
    public int limit = 1;
    public int minMatch = DEFAULT_MIN_MATCH;

    /** The first bad field's name, or null when the query is fine. */
    public String check() {
        if (kinds.isEmpty()) return "kinds";
        for (String k : kinds) {
            if (k == null || k.isEmpty()) return "kinds";
        }
        if (near == null) return "near";
        if (radius < 1 || radius > MAX_RADIUS) return "radius";
        if (limit < 1 || limit > 20) return "limit";
        if (minMatch < 1 || minMatch > 100) return "minMatch";
        return null;
    }

    /** True when one of the kinds covers this feature. */
    public boolean covers(PrefabFeature f) {
        for (String k : kinds) {
            if (k.equals("any")) return true;
            if (Families.underPrefix(f.family, k) || Families.underPrefix(k, f.family)) {
                // A kind deeper than the family (Npc/Kweebec/Village) must match a piece's name.
                if (k.length() <= f.family.length()) return true;
                for (PrefabHit h : f.pieces) {
                    if (Families.underPrefix(h.prefab, k)) return true;
                }
            }
        }
        return false;
    }
}
