package halsmapper.core.places;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.markers.WorldPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code findSites}' query (contract §4), checked. Unknown keys and bad values are refused: {@link #reason} and
 * {@link #field} are then set (field like {@code query.radius}) and nothing else is meaningful.
 */
public final class SiteQuery {
    public static final List<String> KINDS = List.of("caveEntrance", "chamber", "deadEnd", "junction", "room", "ravine");
    private static final List<String> KEYS = List.of("kind", "radius", "depth", "fromEntrance", "contains", "excludes",
        "dry", "reachable", "limit", "provisional", "minDistance", "orSurface", "awayFrom");
    private static final List<String> FILTER_KEYS = List.of("blockClass", "block", "fluid");
    public static final int MAX_RADIUS = 512;

    /** Must-have lists ({@code contains}) or must-not-have ({@code excludes}); empty lists when not given. */
    public static final class Filter {
        public final List<String> blockClass = new ArrayList<>();
        public final List<String> block = new ArrayList<>();
        public final List<String> fluid = new ArrayList<>();
        public boolean given;
    }

    public final List<String> kinds = new ArrayList<>();
    public int radius = 128;
    /** Contract 0.6: sites closer than this to {@code near} (straight-line) are skipped. */
    public int minDistance;
    public Integer depthMin, depthMax, fromMin, fromMax;
    public final Filter contains = new Filter();
    public final Filter excludes = new Filter();
    public boolean dry;
    public boolean reachable;
    /** Contract 0.6, amended (HM-D045): no site of the kinds fits, so answer a surface spot ({@code kind: surface}). */
    public boolean orSurface;
    /**
     * Contract 0.6, amended (HM-D048): areas to keep out of, at most {@link #AWAY_MAX}: no answer (site or surface spot)
     * within {@code radius} blocks, straight-line, of {@code pos}; applied before {@code limit}.
     */
    public final List<Away> awayFrom = new java.util.ArrayList<>();
    public static final int AWAY_MAX = 16;
    public static final int AWAY_RADIUS_MAX = 256;

    /** One {@code awayFrom} entry. */
    public static final class Away {
        public final WorldPos pos;
        public final int radius;

        Away(WorldPos pos, int radius) {
            this.pos = pos;
            this.radius = radius;
        }
    }

    /** True when {@code p} in {@code world} lies inside one of the {@code awayFrom} areas. */
    public boolean keptAway(String world, halsmapper.core.geom.Pos p) {
        for (Away a : awayFrom) {
            if (!a.pos.world.equals(world)) continue;
            if (a.pos.pos().dist2(p) <= (long) a.radius * a.radius) return true;
        }
        return false;
    }
    public int limit = 1;
    public boolean provisional;
    public String reason;
    public String field;

    public boolean ok() {
        return reason == null;
    }

    private SiteQuery fail(String f) {
        reason = "badArgument";
        field = "query" + (f.isEmpty() ? "" : "." + f);
        return this;
    }

    /** A whole number from JSON (Long) or Java (Integer, Short); null otherwise. */
    static Long whole(Object v) {
        if (v instanceof Long) return (Long) v;
        if (v instanceof Integer || v instanceof Short || v instanceof Byte) return ((Number) v).longValue();
        return null;
    }

    public static SiteQuery parse(Map<String, Object> m) {
        SiteQuery q = new SiteQuery();
        if (m == null) return q.fail("");
        for (String k : m.keySet()) {
            if (!KEYS.contains(k)) return q.fail(k);
        }
        Object kind = m.get("kind");
        if (kind instanceof String) {
            q.kinds.add((String) kind);
        } else if (kind instanceof List) {
            for (Object o : (List<?>) kind) {
                if (!(o instanceof String)) return q.fail("kind");
                if (!q.kinds.contains(o)) q.kinds.add((String) o);
            }
        } else {
            return q.fail("kind");
        }
        if (q.kinds.isEmpty()) return q.fail("kind");
        for (String k : q.kinds) {
            if (!KINDS.contains(k)) return q.fail("kind");
        }
        if (m.containsKey("minDistance")) {
            Long d = whole(m.get("minDistance"));
            if (d == null || d < 0 || d > MAX_RADIUS) return q.fail("minDistance");
            q.minDistance = (int) (long) d;
        }
        if (m.containsKey("radius")) {
            Long r = whole(m.get("radius"));
            if (r == null || r < 1 || r > MAX_RADIUS) return q.fail("radius");
            q.radius = (int) (long) r;
        }
        if (m.containsKey("limit")) {
            Long l = whole(m.get("limit"));
            if (l == null || l < 1 || l > 20) return q.fail("limit");
            q.limit = (int) (long) l;
        }
        if (m.containsKey("depth")) {
            Integer[] r = range(m.get("depth"));
            if (r == null) return q.fail("depth");
            q.depthMin = r[0];
            q.depthMax = r[1];
        }
        if (m.containsKey("fromEntrance")) {
            Integer[] r = range(m.get("fromEntrance"));
            if (r == null) return q.fail("fromEntrance");
            q.fromMin = r[0];
            q.fromMax = r[1];
        }
        for (String b : new String[] {"dry", "reachable", "provisional", "orSurface"}) {
            if (!m.containsKey(b)) continue;
            if (!(m.get(b) instanceof Boolean)) return q.fail(b);
            boolean v = (Boolean) m.get(b);
            if (b.equals("dry")) q.dry = v;
            else if (b.equals("reachable")) q.reachable = v;
            else if (b.equals("orSurface")) q.orSurface = v;
            else q.provisional = v;
        }
        if (m.containsKey("awayFrom")) {
            if (!(m.get("awayFrom") instanceof List)) return q.fail("awayFrom");
            List<?> l = (List<?>) m.get("awayFrom");
            if (l.size() > AWAY_MAX) return q.fail("awayFrom");
            for (Object o : l) {
                if (!(o instanceof Map)) return q.fail("awayFrom");
                Map<?, ?> e = (Map<?, ?>) o;
                for (Object k : e.keySet()) if (!"pos".equals(k) && !"radius".equals(k)) return q.fail("awayFrom");
                WorldPos wp = WorldPos.fromJson(e.get("pos"));
                Long r = whole(e.get("radius"));
                if (wp == null || r == null || r < 0 || r > AWAY_RADIUS_MAX) return q.fail("awayFrom");
                q.awayFrom.add(new Away(wp, (int) (long) r));
            }
        }
        String bad = filter(m.get("contains"), q.contains, m.containsKey("contains"));
        if (bad != null) return q.fail("contains" + bad);
        bad = filter(m.get("excludes"), q.excludes, m.containsKey("excludes"));
        if (bad != null) return q.fail("excludes" + bad);
        return q;
    }

    /** {min, max}, either optional, whole, min <= max. Null when malformed. */
    private static Integer[] range(Object v) {
        if (!(v instanceof Map)) return null;
        Map<?, ?> m = (Map<?, ?>) v;
        Integer[] r = new Integer[2];
        for (Object k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        if (m.containsKey("min")) {
            Long n = whole(m.get("min"));
            if (n == null) return null;
            r[0] = (int) (long) n;
        }
        if (m.containsKey("max")) {
            Long n = whole(m.get("max"));
            if (n == null) return null;
            r[1] = (int) (long) n;
        }
        if (r[0] != null && r[1] != null && r[0] > r[1]) return null;
        return r;
    }

    /** Null when fine (or absent), else the field suffix that's wrong, e.g. {@code .blockClass}. */
    private static String filter(Object v, Filter into, boolean present) {
        if (!present) return null;
        if (!(v instanceof Map)) return "";
        into.given = true;
        Map<?, ?> m = (Map<?, ?>) v;
        for (Object k : m.keySet()) {
            if (!FILTER_KEYS.contains(k)) return "." + k;
        }
        for (String k : FILTER_KEYS) {
            if (!m.containsKey(k)) continue;
            Object l = m.get(k);
            if (!(l instanceof List)) return "." + k;
            List<String> dst = k.equals("blockClass") ? into.blockClass : k.equals("block") ? into.block : into.fluid;
            for (Object o : (List<?>) l) {
                if (!(o instanceof String)) return "." + k;
                if (k.equals("blockClass") && BlockClass.byId((String) o) == null) return "." + k;
                dst.add((String) o);
            }
        }
        return null;
    }
}
