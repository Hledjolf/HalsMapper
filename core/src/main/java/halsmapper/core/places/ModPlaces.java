package halsmapper.core.places;

import halsmapper.core.markers.Marker;
import halsmapper.core.markers.MarkerBook;
import halsmapper.core.markers.Owners;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.world.ChunkSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One mod's {@code Places} (contract §2): every call checked against the mod id it was bound to. Values are JSON
 * values in the contract's shapes (maps, lists, Long, String, Boolean); the adapter converts to and from the API
 * jar's records. Handle calls return the handle's id.
 */
public final class ModPlaces {
    private static final List<String> MARKER_KEYS = List.of("owner", "viewers", "pos", "label", "icon", "shape", "radius", "expires");
    public static final List<String> STYLES = List.of("detailed", "terse", "riddle");

    private final PlacesCore core;
    public final String modId;

    ModPlaces(PlacesCore core, String modId) {
        this.core = core;
        this.modId = modId;
    }

    public Map<String, Object> capabilities() {
        return core.capabilities();
    }

    // ---------------------------------------------------------------------------------------------------
    // Markers (at once)
    // ---------------------------------------------------------------------------------------------------

    /** {@code {ok: true, id}} or {@code {ok: false, reason, field}}. */
    public Map<String, Object> addMarker(Map<String, Object> req) {
        if (req == null) return refused("badArgument", "owner");
        for (String k : req.keySet()) {
            if (!MARKER_KEYS.contains(k)) return refused("badArgument", k);
        }
        MarkerBook.Spec s = new MarkerBook.Spec();
        Object owner = req.get("owner");
        if (!(owner instanceof String) || !Owners.isUnder((String) owner, modId)) return refused("badArgument", "owner");
        s.owner = (String) owner;
        s.modId = modId;
        s.source = "api";
        Object viewers = req.get("viewers");
        if ("ops".equals(viewers)) {
            s.ops = true;
        } else if ("all".equals(viewers)) {
            s.all = true;
        } else if (viewers instanceof List && !((List<?>) viewers).isEmpty()) {
            for (Object p : (List<?>) viewers) {
                if (!(p instanceof String) || ((String) p).isEmpty()) return refused("badArgument", "viewers");
                s.players.add((String) p);
            }
        } else {
            return refused("badArgument", "viewers");
        }
        s.pos = WorldPos.fromJson(req.get("pos"));
        if (s.pos == null) return refused("badArgument", "pos");
        if (!(req.get("label") instanceof String)) return refused("badArgument", "label");
        s.label = (String) req.get("label");
        if (req.containsKey("icon")) {
            if (!(req.get("icon") instanceof String)) return refused("badIcon", "icon");
            s.icon = (String) req.get("icon");
        }
        Object shape = req.containsKey("shape") ? req.get("shape") : "exact";
        if ("vague".equals(shape)) {
            s.vague = true;
            Long r = SiteQuery.whole(req.get("radius"));
            if (r == null) return refused("badArgument", "radius");
            s.radius = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, r));
        } else if (!"exact".equals(shape)) {
            return refused("badArgument", "shape");
        }
        if (req.containsKey("expires")) {
            Long t = SiteQuery.whole(req.get("expires"));
            if (t == null || t <= 0) return refused("badArgument", "expires");
            s.expires = t;
        }
        MarkerBook.Outcome o = core.book.add(s);
        if (!o.ok) return refused(o.reason, o.field);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", Boolean.TRUE);
        m.put("id", o.id);
        return m;
    }

    private static Map<String, Object> refused(String reason, String field) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", Boolean.FALSE);
        m.put("reason", reason);
        if (field != null) m.put("field", field);
        return m;
    }

    /** Only a marker this mod added. */
    public boolean removeMarker(String id) {
        Marker m = id == null ? null : core.book.get(id);
        if (m == null || !modId.equals(m.modId)) return false;
        return core.book.remove(id);
    }

    /** 0 when the prefix isn't under this mod's id. */
    public int removeByOwner(String prefix) {
        if (!Owners.prefixUnder(prefix, modId)) return 0;
        return core.book.removeByOwner(prefix);
    }

    /** The contract's MarkerInfo shape; empty when the prefix isn't under this mod's id. */
    public List<Object> listByOwner(String prefix) {
        List<Object> out = new ArrayList<>();
        if (!Owners.prefixUnder(prefix, modId)) return out;
        for (Marker m : core.book.listByOwner(prefix)) out.add(MarkerBook.markerJson(m, false));
        return out;
    }

    // ---------------------------------------------------------------------------------------------------
    // Later calls: handles
    // ---------------------------------------------------------------------------------------------------

    public String findSites(Object near, Map<String, Object> query) {
        what = "findSites near " + near + " " + query;
        WorldPos at = WorldPos.fromJson(near);
        if (at == null) return answered(Answer.failed("badArgument", "near"));
        SiteQuery q = SiteQuery.parse(query);
        if (!q.ok()) return answered(Answer.failed(q.reason, q.field));
        List<Searches.SiteSearch> use = new ArrayList<>();
        for (String k : q.kinds) {
            Searches.SiteSearch found = null;
            for (Searches.SiteSearch s : core.siteSearches) {
                if (s.kinds().contains(k)) {
                    found = s;
                    break;
                }
            }
            if (found == null || (q.reachable && !found.reachable())) return answered(Answer.notAvailable());
            if (!use.contains(found)) use.add(found);
        }
        ChunkSource w = core.worlds.world(at.world);
        if (w == null) return answered(Answer.failed("worldNotLoaded", "near"));
        List<PlaceJob> jobs = new ArrayList<>();
        for (Searches.SiteSearch s : use) jobs.add(s.start(w, at, q));
        return started(jobs.size() == 1 ? jobs.get(0) : new MergedSites(jobs, q.limit));
    }

    public String findPrefabs(Object near, Map<String, Object> query) {
        what = "findPrefabs near " + near + " " + query;
        WorldPos at = WorldPos.fromJson(near);
        if (at == null) return answered(Answer.failed("badArgument", "near"));
        PrefabSpec q = PrefabSpec.parse(query);
        if (!q.ok()) return answered(Answer.failed(q.reason, q.field));
        if (core.prefabSearch == null) return answered(Answer.notAvailable());
        ChunkSource w = core.worlds.world(at.world);
        if (w == null) return answered(Answer.failed("worldNotLoaded", "near"));
        return started(core.prefabSearch.start(w, at, q));
    }

    /**
     * {@code site}: a SiteRef {@code {id, pos}} (id may be absent) or a bare Pos. {@code forPlayer} may be null.
     */
    public String describeSite(Object site, String style, String forPlayer) {
        what = "describeSite " + site + " " + style;
        String siteId = null;
        WorldPos at = WorldPos.fromJson(site);
        if (at == null && site instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) site;
            if (m.get("id") instanceof String) siteId = (String) m.get("id");
            at = WorldPos.fromJson(m.get("pos"));
        }
        if (at == null) return answered(Answer.failed("badArgument", "site"));
        if (!STYLES.contains(style)) return answered(Answer.failed("badArgument", "style"));
        if (core.siteDescriber == null || !core.siteDescriber.styles().contains(style)) {
            return answered(Answer.notAvailable());
        }
        ChunkSource w = core.worlds.world(at.world);
        if (w == null) return answered(Answer.failed("worldNotLoaded", "site"));
        return started(core.siteDescriber.start(w, siteId, at, style, forPlayer));
    }

    public String describeRoute(Object from, Object to, String style, String forPlayer) {
        what = "describeRoute " + from + " to " + to + " " + style;
        WorldPos a = WorldPos.fromJson(from);
        if (a == null) return answered(Answer.failed("badArgument", "from"));
        String toId = null;
        WorldPos b = WorldPos.fromJson(to);
        if (b == null && to instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) to;
            if (m.get("id") instanceof String) toId = (String) m.get("id");
            b = WorldPos.fromJson(m.get("pos"));
        }
        if (b == null) return answered(Answer.failed("badArgument", "to"));
        if (!STYLES.contains(style)) return answered(Answer.failed("badArgument", "style"));
        if (core.routeDescriber == null || !core.routeDescriber.styles().contains(style)) {
            return answered(Answer.notAvailable());
        }
        ChunkSource w = core.worlds.world(a.world);
        if (w == null) return answered(Answer.failed("worldNotLoaded", "from"));
        return started(core.routeDescriber.start(w, a, toId, b, style, forPlayer));
    }

    /** {@code findNearest} (contract §5a). */
    public String findNearest(Object near, Map<String, Object> query) {
        what = "findNearest near " + near + " " + query;
        WorldPos at = WorldPos.fromJson(near);
        if (at == null) return answered(Answer.failed("badArgument", "near"));
        NearestQuery q = NearestQuery.parse(query);
        if (!q.ok()) return answered(Answer.failed(q.reason, q.field));
        if (!q.exposed && !core.modsSeeBuried) return answered(Answer.failed("badArgument", "query.exposed"));
        if (core.nearestSearch == null || !core.nearestSearch.kinds().contains(q.kind)) {
            return answered(Answer.notAvailable());
        }
        ChunkSource w = core.worlds.world(at.world);
        if (w == null) return answered(Answer.failed("worldNotLoaded", "near"));
        PlaceJob job = core.nearestSearch.start(w, at, q);
        if (job == null) return answered(Answer.failed("badArgument", "query.what"));
        return started(job);
    }

    /** {@code findRoute} (contract §6a). {@code to}: a SiteRef {@code {id, pos}} or a Pos. */
    public String findRoute(Object from, Object to, Map<String, Object> query) {
        what = "findRoute " + from + " to " + to + " " + query;
        WorldPos a = WorldPos.fromJson(from);
        if (a == null) return answered(Answer.failed("badArgument", "from"));
        String toId = null;
        WorldPos b = WorldPos.fromJson(to);
        if (b == null && to instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) to;
            if (m.get("id") instanceof String) toId = (String) m.get("id");
            b = WorldPos.fromJson(m.get("pos"));
        }
        if (b == null) return answered(Answer.failed("badArgument", "to"));
        // A route stays in one world: there's no way between worlds to walk, so a target in another is refused.
        if (!a.world.equals(b.world)) return answered(Answer.failed("badArgument", "to"));
        RouteQuery q = RouteQuery.parse(query);
        if (!q.ok()) return answered(Answer.failed(q.reason, q.field));
        if (core.routeSearch == null) return answered(Answer.notAvailable());
        ChunkSource w = core.worlds.world(a.world);
        if (w == null) return answered(Answer.failed("worldNotLoaded", "from"));
        return started(core.routeSearch.start(w, a, toId, b, q));
    }

    /**
     * {@code suggestMark} (contract §6b), at once: a block id, or null (the API's empty Optional) when there's no
     * suggester, the site is malformed or unknown, or every mark occurs nearby.
     */
    public String suggestMark(Object site) {
        return suggestMark(site, "unusual");
    }

    /** As above, with a style (contract 0.6): {@code unusual} or {@code quiet}; null for any other. */
    public String suggestMark(Object site, String style) {
        what = "suggestMark " + site + " " + style;
        if (core.markSuggester == null) return null;
        String siteId = null;
        WorldPos at = WorldPos.fromJson(site);
        if (at == null && site instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) site;
            if (m.get("id") instanceof String) siteId = (String) m.get("id");
            at = WorldPos.fromJson(m.get("pos"));
        }
        if (at == null) return null;
        ChunkSource w = core.worlds.world(at.world);
        if (w == null) return null;
        return core.markSuggester.suggest(w, siteId, at, style);
    }

    /** The call being made, for the log line on a {@code none} or {@code failed} answer (HM-D045). */
    private String what;

    private String answered(Answer a) {
        return core.answered(modId, what, a);
    }

    private String started(PlaceJob job) {
        return core.started(modId, what, job);
    }

    public Answer poll(String handle) {
        return core.poll(modId, handle);
    }

    public void cancel(String handle) {
        core.cancel(modId, handle);
    }

    /** Several site searches in turn, results merged nearest first and cut to the limit. */
    private static final class MergedSites implements PlaceJob {
        private final List<PlaceJob> jobs;
        private final int limit;
        private int at;
        private final List<Object> merged = new ArrayList<>();

        MergedSites(List<PlaceJob> jobs, int limit) {
            this.jobs = jobs;
            this.limit = limit;
        }

        @Override
        public Status step(halsmapper.core.work.Slice slice) {
            while (at < jobs.size()) {
                Status s = jobs.get(at).step(slice);
                if (s == Status.CONTINUE) return s;
                if (s == Status.FAILED) return s;
                Object r = jobs.get(at).result();
                if (r instanceof List) merged.addAll((List<?>) r);
                at++;
                if (slice.expired()) return at < jobs.size() ? Status.CONTINUE : finish();
            }
            return finish();
        }

        private Status finish() {
            merged.sort((a, b) -> Long.compare(dist(a), dist(b)));
            while (merged.size() > limit) merged.remove(merged.size() - 1);
            return Status.DONE;
        }

        private static long dist(Object o) {
            if (!(o instanceof Map)) return Long.MAX_VALUE;
            Object d = ((Map<?, ?>) o).get("distance");
            return d instanceof Long ? (Long) d : Long.MAX_VALUE;
        }

        @Override
        public Object result() {
            return merged;
        }

        @Override
        public int surveyed() {
            int least = -1;
            for (PlaceJob j : jobs) {
                int s = j.surveyed();
                if (s >= 0 && (least < 0 || s < least)) least = s;
            }
            return least;
        }

        @Override
        public String why() {
            StringBuilder b = new StringBuilder();
            for (PlaceJob j : jobs) {
                String w = j.why();
                if (w != null) b.append(b.length() > 0 ? "; " : "").append(w);
            }
            return b.length() == 0 ? null : b.toString();
        }
    }
}
