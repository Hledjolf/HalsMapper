package halsmapper.core.places;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** {@code findPrefabs}' query (contract §5), checked like {@link SiteQuery}. */
public final class PrefabSpec {
    private static final List<String> KEYS = List.of("kinds", "radius", "limit", "minMatch");

    public final List<String> kinds = new ArrayList<>();
    public int radius = 128;
    public int limit = 1;
    public int minMatch = 85;
    public String reason;
    public String field;

    public boolean ok() {
        return reason == null;
    }

    private PrefabSpec fail(String f) {
        reason = "badArgument";
        field = "query." + f;
        return this;
    }

    public static PrefabSpec parse(Map<String, Object> m) {
        PrefabSpec q = new PrefabSpec();
        if (m == null) return q.fail("kinds");
        for (String k : m.keySet()) {
            if (!KEYS.contains(k)) return q.fail(k);
        }
        Object kinds = m.get("kinds");
        if (!(kinds instanceof List) || ((List<?>) kinds).isEmpty()) return q.fail("kinds");
        for (Object o : (List<?>) kinds) {
            if (!(o instanceof String) || ((String) o).isEmpty()) return q.fail("kinds");
            if (!q.kinds.contains(o)) q.kinds.add((String) o);
        }
        if (m.containsKey("radius")) {
            Long r = SiteQuery.whole(m.get("radius"));
            if (r == null || r < 1 || r > SiteQuery.MAX_RADIUS) return q.fail("radius");
            q.radius = (int) (long) r;
        }
        if (m.containsKey("limit")) {
            Long l = SiteQuery.whole(m.get("limit"));
            if (l == null || l < 1 || l > 20) return q.fail("limit");
            q.limit = (int) (long) l;
        }
        if (m.containsKey("minMatch")) {
            Long n = SiteQuery.whole(m.get("minMatch"));
            if (n == null || n < 0 || n > 100) return q.fail("minMatch");
            q.minMatch = (int) (long) n;
        }
        return q;
    }
}
