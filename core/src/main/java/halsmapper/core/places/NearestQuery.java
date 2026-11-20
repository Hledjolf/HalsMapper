package halsmapper.core.places;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code findNearest}'s query (contract §5a), checked like {@link SiteQuery}: unknown keys and bad values are
 * refused, and {@link #reason} and {@link #field} are then set.
 */
public final class NearestQuery {
    public static final List<String> KINDS = List.of("ore", "block", "fluid", "mob", "spawner");
    private static final List<String> KEYS = List.of("kind", "what", "radius", "exposed", "limit");

    public String kind;
    /** One or more of: a game id, an id prefix ending at an underscore, a block class, or {@code any}. */
    public final List<String> what = new ArrayList<>();
    public int radius = 128;
    public boolean exposed = true;
    public int limit = 1;
    public String reason;
    public String field;

    public boolean ok() {
        return reason == null;
    }

    NearestQuery fail(String f) {
        reason = "badArgument";
        field = "query" + (f.isEmpty() ? "" : "." + f);
        return this;
    }

    public boolean any() {
        return what.contains("any");
    }

    public static NearestQuery parse(Map<String, Object> m) {
        NearestQuery q = new NearestQuery();
        if (m == null) return q.fail("kind");
        for (String k : m.keySet()) {
            if (!KEYS.contains(k)) return q.fail(k);
        }
        Object kind = m.get("kind");
        if (!(kind instanceof String) || !KINDS.contains(kind)) return q.fail("kind");
        q.kind = (String) kind;
        Object what = m.containsKey("what") ? m.get("what") : "any";
        if (what instanceof String) {
            if (((String) what).isEmpty()) return q.fail("what");
            q.what.add((String) what);
        } else if (what instanceof List && !((List<?>) what).isEmpty()) {
            for (Object o : (List<?>) what) {
                if (!(o instanceof String) || ((String) o).isEmpty()) return q.fail("what");
                if (!q.what.contains(o)) q.what.add((String) o);
            }
        } else {
            return q.fail("what");
        }
        if (m.containsKey("radius")) {
            Long r = SiteQuery.whole(m.get("radius"));
            if (r == null || r < 1 || r > SiteQuery.MAX_RADIUS) return q.fail("radius");
            q.radius = (int) (long) r;
        }
        if (m.containsKey("exposed")) {
            if (!(m.get("exposed") instanceof Boolean)) return q.fail("exposed");
            q.exposed = (Boolean) m.get("exposed");
        }
        if (m.containsKey("limit")) {
            Long l = SiteQuery.whole(m.get("limit"));
            if (l == null || l < 1 || l > 20) return q.fail("limit");
            q.limit = (int) (long) l;
        }
        return q;
    }

    /**
     * True when {@code key} answers one of the {@code what} entries: {@code any}, the key itself, a block class
     * id, or an id prefix ending at an underscore boundary ({@code Ore_Copper} answers {@code Ore_Copper_Stone};
     * HM-009 item 3). Case matters, as in the game's ids.
     */
    public static boolean answers(String what, String key, String classId) {
        if ("any".equals(what) || what.equals(key)) return true;
        if (classId != null && classId.equals(what)) return true;
        return key.length() > what.length() && key.startsWith(what) && key.charAt(what.length()) == '_';
    }
}
