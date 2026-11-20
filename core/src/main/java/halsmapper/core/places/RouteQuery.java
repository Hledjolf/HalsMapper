package halsmapper.core.places;

import java.util.List;
import java.util.Map;

/** {@code findRoute}'s query (contract §6a), every key optional, checked like {@link SiteQuery}. */
public final class RouteQuery {
    private static final List<String> KEYS = List.of("outward", "checkpoints", "noSwim", "noHazard", "maxLength", "end", "mode", "maxGap");

    /**
     * {@code outward} (redefined 2026-11-18, HM-D050): {@code off} (false, the default), {@code true} (refuse a route
     * that retraces: {@code none}, reason {@code retraces}), or {@code prefer} (answer it anyway, flagged
     * {@code retraces: true}). See {@link halsmapper.core.path.RouteShape#retraces}.
     */
    public String outward = "off";
    /** {@code all}, {@code records}, or (with {@link #count} set) a number. */
    public String checkpoints = "all";
    /** With {@code checkpoints} a number: how many records to keep; otherwise 0. */
    public int count;
    public boolean noSwim = true;
    public boolean noHazard = true;
    public int maxLength = 600;
    /**
     * Contract 0.6: {@code site} (the last node is the site's standing spot) or {@code placement} (the treasure's
     * placement spot in the site, V1.2 §2.2; {@code none} if it has none).
     */
    public String end = "site";
    /** With {@code end: placement}: which mode's placement rules apply. */
    public String mode = "easy";
    /**
     * Contract 0.6 (amended, HM-D043): with {@code records} or a number, no two consecutive checkpoints more than this
     * many paces apart along the route; the cave mouth is always one when the route goes underground. 0 = off.
     */
    public int maxGap = 24;
    public String reason;
    public String field;

    public boolean ok() {
        return reason == null;
    }

    private RouteQuery fail(String f) {
        reason = "badArgument";
        field = "query." + f;
        return this;
    }

    public static RouteQuery parse(Map<String, Object> m) {
        RouteQuery q = new RouteQuery();
        if (m == null) return q;
        for (String k : m.keySet()) {
            if (!KEYS.contains(k)) return q.fail(k);
        }
        if (m.containsKey("outward")) {
            Object o = m.get("outward");
            if (Boolean.TRUE.equals(o)) q.outward = "true";
            else if (Boolean.FALSE.equals(o)) q.outward = "off";
            else if ("prefer".equals(o)) q.outward = "prefer";
            else return q.fail("outward");
        }
        for (String b : List.of("noSwim", "noHazard")) {
            if (!m.containsKey(b)) continue;
            if (!(m.get(b) instanceof Boolean)) return q.fail(b);
            boolean v = (Boolean) m.get(b);
            if (b.equals("noSwim")) q.noSwim = v;
            else q.noHazard = v;
        }
        if (m.containsKey("checkpoints")) {
            Object c = m.get("checkpoints");
            Long n = SiteQuery.whole(c);
            if (n != null) {
                if (n < 1 || n > 64) return q.fail("checkpoints");
                q.checkpoints = "number";
                q.count = (int) (long) n;
            } else if ("all".equals(c) || "records".equals(c)) {
                q.checkpoints = (String) c;
            } else {
                return q.fail("checkpoints");
            }
        }
        if (m.containsKey("end")) {
            Object e = m.get("end");
            if (!"site".equals(e) && !"placement".equals(e)) return q.fail("end");
            q.end = (String) e;
        }
        if (m.containsKey("mode")) {
            Object md = m.get("mode");
            if (!"easy".equals(md) && !"medium".equals(md) && !"hard".equals(md)) return q.fail("mode");
            q.mode = (String) md;
        }
        if (m.containsKey("maxGap")) {
            Long g = SiteQuery.whole(m.get("maxGap"));
            if (g == null || g < 0 || g > 100000) return q.fail("maxGap");
            q.maxGap = (int) (long) g;
        }
        if (m.containsKey("maxLength")) {
            Long l = SiteQuery.whole(m.get("maxLength"));
            if (l == null || l < 1 || l > 100000) return q.fail("maxLength");
            q.maxLength = (int) (long) l;
        }
        return q;
    }
}
