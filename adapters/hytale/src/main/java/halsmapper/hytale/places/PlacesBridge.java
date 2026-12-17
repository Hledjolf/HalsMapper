package halsmapper.hytale.places;

import halsmapper.core.places.Answer;
import halsmapper.core.places.ModPlaces;
import halsmapper.core.places.PlacesCore;
import hledjolf.halsmapper.api.Capabilities;
import hledjolf.halsmapper.api.Fact;
import hledjolf.halsmapper.api.Handle;
import hledjolf.halsmapper.api.HuntStarter;
import hledjolf.halsmapper.api.MarkerInfo;
import hledjolf.halsmapper.api.MarkerRequest;
import hledjolf.halsmapper.api.MarkerResult;
import hledjolf.halsmapper.api.NearestResult;
import halsmapper.core.placements.Placement;
import hledjolf.halsmapper.api.PlacementResult;
import hledjolf.halsmapper.api.Places;
import hledjolf.halsmapper.api.Progress;
import hledjolf.halsmapper.api.PollResult;
import hledjolf.halsmapper.api.PollStatus;
import hledjolf.halsmapper.api.Pos;
import hledjolf.halsmapper.api.PrefabQuery;
import hledjolf.halsmapper.api.PrefabResult;
import hledjolf.halsmapper.api.RouteNode;
import hledjolf.halsmapper.api.RouteResult;
import hledjolf.halsmapper.api.RouteStep;
import hledjolf.halsmapper.api.RouteText;
import hledjolf.halsmapper.api.SiteRef;
import hledjolf.halsmapper.api.SiteResult;
import hledjolf.halsmapper.api.SiteText;
import hledjolf.halsmapper.api.Text;
import hledjolf.halsmapper.api.Viewers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/**
 * The {@code halsmapper.places} API jar's {@link Places}, bound to one mod id, over the core's {@link ModPlaces}
 * (contract §2). Converts the API's records to and from the core's JSON-shaped maps. Every call takes the core's
 * lock, so the single-threaded core is never entered twice at once. Jobs a call starts go to {@code jobs}.
 */
public final class PlacesBridge implements Places {
    private enum Kind { SITES, PREFABS, NEAREST, ROUTE, SITE_TEXT, ROUTE_TEXT }

    private final Object lock;
    private final PlacesCore core;
    private final ModPlaces places;
    private final BiConsumer<PlacesCore, String> afterCall;
    private final Map<String, Kind> kinds = new HashMap<>();
    private final PlacementSource source;
    /** Contract §5c's handles, kept here: the core never sees them. */
    private final Map<String, Asked> asked = new LinkedHashMap<>();
    private long nextAsk = 1;
    private final java.util.function.LongSupplier clock;

    /** Where the generator's placements come from (contract §5c): {@code halsmapper.hytale.Generator}. */
    public interface PlacementSource {
        /** False when reading the generator is switched off: {@code capabilities().placements} is then false. */
        boolean reading();

        /** What has any part in a chunk; completes with null where it can't be answered. */
        CompletableFuture<List<Placement>> in(String world, int cx, int cz);

        /** Everything within {@code radius} across, and their parents; completes with null where it can't be answered. */
        CompletableFuture<List<Placement>> near(String world, halsmapper.core.geom.Pos at, int radius);
    }

    /** A {@code placements} or {@code placementsNear} call. */
    private static final class Asked {
        final String world;
        final CompletableFuture<List<Placement>> answer;
        final long started;
        long done = -1;

        Asked(String world, CompletableFuture<List<Placement>> answer, long started) {
            this.world = world;
            this.answer = answer;
            this.started = started;
        }
    }

    /** Handles of §5c start with this. */
    static final String ASKED = "placements:";
    /** A §5c answer is kept this long after it's done (contract §1.2). */
    static final long KEEP_MS = 60_000;
    /** And a §5c call that hasn't answered by then ends {@code failed: timeout} (contract §1.2). */
    static final long LONGEST_MS = 5 * 60_000;

    /**
     * @param afterCall run (under the lock) after every call that may start work, with the world the call named: the
     *                  plugin drains the core's jobs into that world's work there
     */
    public PlacesBridge(Object lock, PlacesCore core, String modId, BiConsumer<PlacesCore, String> afterCall) {
        this(lock, core, modId, afterCall, null, System::currentTimeMillis);
    }

    /** With the generator's placements (contract §5c); {@code source} may be null. */
    public PlacesBridge(Object lock, PlacesCore core, String modId, BiConsumer<PlacesCore, String> afterCall,
                        PlacementSource source, java.util.function.LongSupplier clock) {
        this.lock = lock;
        this.core = core;
        this.places = core.bind(modId);
        this.afterCall = afterCall;
        this.source = source;
        this.clock = clock;
    }

    // ---------------------------------------------------------------------------------------------------
    // Conversions
    // ---------------------------------------------------------------------------------------------------

    static Map<String, Object> pos(Pos p) {
        if (p == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("world", p.world());
        m.put("x", (long) p.x());
        m.put("y", (long) p.y());
        m.put("z", (long) p.z());
        return m;
    }

    static Pos pos(Object v) {
        if (!(v instanceof Map)) return null;
        Map<?, ?> m = (Map<?, ?>) v;
        return new Pos(String.valueOf(m.get("world")), num(m.get("x")), num(m.get("y")), num(m.get("z")));
    }

    static int num(Object v) {
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    static Object viewers(Viewers v) {
        if (v == null) return null;
        if (v.all()) return "all";
        if (v.ops() && (v.players() == null || v.players().isEmpty())) return "ops";
        List<Object> l = new ArrayList<>();
        if (v.players() != null) {
            for (UUID u : v.players()) l.add(u.toString());
        }
        return l;
    }

    static Viewers viewers(Object v) {
        if ("all".equals(v)) return Viewers.everyone();
        if ("ops".equals(v)) return Viewers.operators();
        List<UUID> players = new ArrayList<>();
        boolean ops = false;
        if (v instanceof List) {
            for (Object o : (List<?>) v) {
                if ("ops".equals(o)) {
                    ops = true;
                    continue;
                }
                try {
                    players.add(UUID.fromString(String.valueOf(o)));
                } catch (IllegalArgumentException e) {
                    // A viewer that isn't a player id can't be shown in the record; skip it.
                }
            }
        }
        return new Viewers(players, ops, false);
    }

    static Map<String, Object> markerRequest(MarkerRequest r) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (r == null) return m;
        m.put("owner", r.owner());
        m.put("viewers", viewers(r.viewers()));
        m.put("pos", pos(r.pos()));
        m.put("label", r.label());
        if (r.icon() != null) m.put("icon", r.icon());
        if (r.shape() != null) m.put("shape", r.shape());
        if ("vague".equals(r.shape())) m.put("radius", (long) r.radius());
        if (r.expires() != null) m.put("expires", r.expires().toEpochMilli());
        return m;
    }

    static MarkerInfo markerInfo(Map<?, ?> m) {
        Object exp = m.get("expires");
        return new MarkerInfo(str(m.get("id")), str(m.get("owner")), viewers(m.get("viewers")), pos(m.get("pos")),
            str(m.get("label")), str(m.get("icon")), str(m.get("shape")), num(m.get("radius")),
            exp instanceof Number ? Instant.ofEpochMilli(((Number) exp).longValue()) : null);
    }

    static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    @SuppressWarnings("unchecked")
    static List<String> strings(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List) {
            for (Object o : (List<Object>) v) out.add(String.valueOf(o));
        }
        return out;
    }

    static Capabilities capabilities(Map<String, Object> m) {
        Object vague = m.get("markers.vague");
        return new Capabilities(str(m.get("contract")), str(m.get("version")), Boolean.TRUE.equals(m.get("markers")),
            vague instanceof String ? (String) vague : "false", strings(m.get("sites")), Boolean.TRUE.equals(m.get("prefabs")),
            strings(m.get("describeSite")), strings(m.get("describeRoute")), strings(m.get("nearest")),
            Boolean.TRUE.equals(m.get("route")), Boolean.TRUE.equals(m.get("marks")),
            Boolean.TRUE.equals(m.get("route.trail")), Boolean.TRUE.equals(m.get("huntStarter")),
            m.get("spawners") == null ? null : str(m.get("spawners")), Boolean.TRUE.equals(m.get("placements")));
    }

    /**
     * The answer to a §5c call: each placement once, then any parent not already in it, so every {@code parent} is an
     * index into the same list.
     */
    static List<PlacementResult> placementResults(String world, List<Placement> found) {
        List<Placement> all = new ArrayList<>();
        Map<Placement, Integer> index = new java.util.IdentityHashMap<>();
        for (Placement p : found) {
            for (Placement q = p; q != null && !index.containsKey(q); q = q.parent) {
                index.put(q, all.size());
                all.add(q);
            }
        }
        List<PlacementResult> out = new ArrayList<>(all.size());
        for (Placement p : all) {
            List<PlacementResult.ColumnShift> shifts = new ArrayList<>();
            List<int[]> cs = p.columnShifts;
            if (cs != null) {
                for (int[] s : cs) shifts.add(new PlacementResult.ColumnShift(s[0], s[1], s[2]));
            }
            out.add(new PlacementResult(p.prefab, new Pos(world, p.origin.x, p.origin.y, p.origin.z), p.yaw, false,
                p.parent == null ? null : index.get(p.parent),
                new Pos(world, p.bounds.minX, p.bounds.minY, p.bounds.minZ), new Pos(world, p.bounds.maxX, p.bounds.maxY, p.bounds.maxZ),
                p.fitted, shifts, p.underground, p.integrity, p.locale));
        }
        return out;
    }

    static Object siteRef(SiteRef s) {
        if (s == null) return null;
        if (s.id() == null) return pos(s.pos());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id());
        if (s.pos() != null) m.put("pos", pos(s.pos()));
        return m;
    }

    static Map<String, Object> prefabQuery(PrefabQuery q) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (q == null) return m;
        m.put("kinds", q.kinds() == null ? null : new ArrayList<Object>(q.kinds()));
        m.put("radius", (long) q.radius());
        m.put("limit", (long) q.limit());
        m.put("minMatch", (long) q.minMatch());
        return m;
    }

    static Text text(Object v) {
        if (!(v instanceof Map)) return null;
        Map<?, ?> m = (Map<?, ?>) v;
        return new Text(str(m.get("text")), str(m.get("lang")));
    }

    static PollStatus status(String id) {
        for (PollStatus s : PollStatus.values()) {
            if (s.id().equals(id)) return s;
        }
        return PollStatus.FAILED;
    }

    private static Object result(Kind kind, Object r) {
        if (r == null || kind == null) return r;
        switch (kind) {
            case SITES: {
                List<SiteResult> out = new ArrayList<>();
                for (Object o : (List<?>) r) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    Pos p = pos(m.get("pos"));
                    out.add(new SiteResult(p, str(m.get("kind")), new SiteRef(str(m.get("site")), p), num(m.get("depth")),
                        num(m.get("distance")), Boolean.TRUE.equals(m.get("provisional"))));
                }
                return out;
            }
            case PREFABS: {
                List<PrefabResult> out = new ArrayList<>();
                for (Object o : (List<?>) r) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    Map<?, ?> b = m.get("bounds") instanceof Map ? (Map<?, ?>) m.get("bounds") : Map.of();
                    out.add(new PrefabResult(str(m.get("family")), str(m.get("prefab")), pos(m.get("pos")), pos(b.get("min")),
                        pos(b.get("max")), num(m.get("rotation")), num(m.get("match")), num(m.get("pieces"))));
                }
                return out;
            }
            case NEAREST: {
                List<NearestResult> out = new ArrayList<>();
                for (Object o : (List<?>) r) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    Pos p = pos(m.get("pos"));
                    Pos stand = pos(m.get("standAt"));
                    String site = str(m.get("site"));
                    out.add(new NearestResult(str(m.get("kind")), p, stand, str(m.get("ref")), num(m.get("count")),
                        site == null ? null : new SiteRef(site, stand != null ? stand : p), num(m.get("distance"))));
                }
                return out;
            }
            case ROUTE: {
                Map<?, ?> m = (Map<?, ?>) r;
                List<RouteNode> nodes = new ArrayList<>();
                if (m.get("nodes") instanceof List) {
                    for (Object o : (List<?>) m.get("nodes")) {
                        Map<?, ?> n = (Map<?, ?>) o;
                        Pos p = pos(n.get("pos"));
                        nodes.add(new RouteNode(p, new SiteRef(str(n.get("site")), p), str(n.get("kind")),
                            Boolean.TRUE.equals(n.get("overland")), num(n.get("distanceFromStart"))));
                    }
                }
                // Contract 1.1: the trail, in the world of the route's nodes.
                String world = nodes.isEmpty() || nodes.get(0).pos() == null ? null : nodes.get(0).pos().world();
                List<Pos> trail = new ArrayList<>();
                if (m.get("trail") instanceof List) {
                    for (Object o : (List<?>) m.get("trail")) {
                        Map<?, ?> p = (Map<?, ?>) o;
                        trail.add(new Pos(world, num(p.get("x")), num(p.get("y")), num(p.get("z"))));
                    }
                }
                return new RouteResult(num(m.get("length")), num(m.get("climb")), num(m.get("drop")), nodes,
                    Boolean.TRUE.equals(m.get("retraces")), trail);
            }
            case SITE_TEXT: {
                Map<?, ?> m = (Map<?, ?>) r;
                List<Fact> facts = new ArrayList<>();
                if (m.get("facts") instanceof List) {
                    for (Object o : (List<?>) m.get("facts")) {
                        Map<?, ?> f = (Map<?, ?>) o;
                        facts.add(new Fact(str(f.get("kind")), str(f.get("key"))));
                    }
                }
                return new SiteText(text(m.get("text")), facts);
            }
            case ROUTE_TEXT: {
                Map<?, ?> m = (Map<?, ?>) r;
                List<RouteStep> steps = new ArrayList<>();
                if (m.get("steps") instanceof List) {
                    for (Object o : (List<?>) m.get("steps")) {
                        Map<?, ?> s = (Map<?, ?>) o;
                        steps.add(new RouteStep(text(s.get("text")), pos(s.get("pos"))));
                    }
                }
                return new RouteText(steps, text(m.get("summary")), num(m.get("length")));
            }
            default:
                return r;
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Places
    // ---------------------------------------------------------------------------------------------------

    @Override
    public Capabilities capabilities() {
        synchronized (lock) {
            Map<String, Object> m = new LinkedHashMap<>(places.capabilities());
            // Contract §5c (proposed for 1.2): the generator's placements, from Hal's Mapper 1.1.
            m.put("placements", source != null && source.reading());
            return capabilities(m);
        }
    }

    @Override
    public MarkerResult addMarker(MarkerRequest request) {
        synchronized (lock) {
            Map<String, Object> r = places.addMarker(markerRequest(request));
            if (Boolean.TRUE.equals(r.get("ok"))) return MarkerResult.ok(str(r.get("id")));
            return MarkerResult.refused(str(r.get("reason")), str(r.get("field")));
        }
    }

    @Override
    public boolean removeMarker(String markerId) {
        synchronized (lock) {
            return places.removeMarker(markerId);
        }
    }

    @Override
    public int removeByOwner(String ownerPrefix) {
        synchronized (lock) {
            return places.removeByOwner(ownerPrefix);
        }
    }

    @Override
    public List<MarkerInfo> listByOwner(String ownerPrefix) {
        synchronized (lock) {
            List<MarkerInfo> out = new ArrayList<>();
            for (Object o : places.listByOwner(ownerPrefix)) out.add(markerInfo((Map<?, ?>) o));
            return out;
        }
    }

    private Handle started(String id, Kind kind, Pos where) {
        if (kinds.size() > 4096) kinds.clear();
        kinds.put(id, kind);
        afterCall.accept(core, where == null ? null : where.world());
        return new Handle(id);
    }

    @Override
    public Handle findSites(Pos near, Map<String, Object> query) {
        synchronized (lock) {
            return started(places.findSites(pos(near), query == null ? null : new LinkedHashMap<>(query)), Kind.SITES, near);
        }
    }

    @Override
    public Handle findPrefabs(Pos near, PrefabQuery query) {
        synchronized (lock) {
            return started(places.findPrefabs(pos(near), prefabQuery(query)), Kind.PREFABS, near);
        }
    }

    @Override
    public Handle findNearest(Pos near, Map<String, Object> query) {
        synchronized (lock) {
            return started(places.findNearest(pos(near), query == null ? null : new LinkedHashMap<>(query)), Kind.NEAREST, near);
        }
    }

    @Override
    public Handle findRoute(Pos from, SiteRef to, Map<String, Object> query) {
        synchronized (lock) {
            return started(places.findRoute(pos(from), siteRef(to), query == null ? null : new LinkedHashMap<>(query)), Kind.ROUTE, from);
        }
    }

    @Override
    public Optional<String> suggestMark(SiteRef site) {
        synchronized (lock) {
            return Optional.ofNullable(places.suggestMark(siteRef(site)));
        }
    }

    @Override
    public Optional<String> suggestMark(SiteRef site, String style) {
        synchronized (lock) {
            return Optional.ofNullable(places.suggestMark(siteRef(site), style));
        }
    }

    @Override
    public Handle describeSite(SiteRef site, String style, UUID forPlayer) {
        synchronized (lock) {
            return started(places.describeSite(siteRef(site), style, forPlayer == null ? null : forPlayer.toString()), Kind.SITE_TEXT, site == null ? null : site.pos());
        }
    }

    @Override
    public Handle describeRoute(Pos from, SiteRef to, String style, UUID forPlayer) {
        synchronized (lock) {
            return started(places.describeRoute(pos(from), siteRef(to), style, forPlayer == null ? null : forPlayer.toString()), Kind.ROUTE_TEXT, from);
        }
    }

    @Override
    public Handle placements(String world, int chunkX, int chunkZ) {
        synchronized (lock) {
            return ask(world, source == null || world == null ? null : source.in(world, chunkX, chunkZ));
        }
    }

    @Override
    public Handle placementsNear(Pos near, int radius) {
        synchronized (lock) {
            if (radius < 0 || radius > halsmapper.hytale.Generator.FURTHEST) return refused("radius");
            if (near == null || near.world() == null) return refused("near");
            return ask(near.world(), source == null ? null
                : source.near(near.world(), new halsmapper.core.geom.Pos(near.x(), near.y(), near.z()), radius));
        }
    }

    /** A §5c handle; {@code answer} null means notAvailable. */
    private Handle ask(String world, CompletableFuture<List<Placement>> answer) {
        long now = clock.getAsLong();
        asked.values().removeIf(a -> a.done >= 0 && now - a.done > KEEP_MS);
        if (asked.size() > 4096) asked.clear();
        String id = ASKED + nextAsk++;
        asked.put(id, new Asked(world, answer == null || (source != null && !source.reading()) ? null : answer, now));
        return new Handle(id);
    }

    private Handle refused(String field) {
        String id = ASKED + nextAsk++ + ":" + field;
        return new Handle(id);
    }

    private PollResult pollAsked(String id) {
        int bad = id.indexOf(':', ASKED.length());
        if (bad >= 0) return new PollResult(PollStatus.FAILED, null, "badArgument", id.substring(bad + 1));
        Asked a = asked.get(id);
        if (a == null) return new PollResult(PollStatus.FAILED, null, "badArgument", "handle");
        long now = clock.getAsLong();
        if (a.answer == null) return new PollResult(PollStatus.NOT_AVAILABLE, null, null, null);
        if (!a.answer.isDone()) {
            if (now - a.started > LONGEST_MS) {
                asked.remove(id);
                return new PollResult(PollStatus.FAILED, null, "timeout", null);
            }
            return PollResult.pending();
        }
        if (a.done < 0) a.done = now;
        List<Placement> found;
        try {
            found = a.answer.getNow(null);
        } catch (RuntimeException e) {
            asked.remove(id);
            return new PollResult(PollStatus.FAILED, null, "internal", null);
        }
        if (found == null) return new PollResult(PollStatus.NOT_AVAILABLE, null, null, null);
        if (found.isEmpty()) return new PollResult(PollStatus.NONE, null, null, null, null, PollResult.NOTHING_MATCHED, 100);
        return new PollResult(PollStatus.OK, placementResults(a.world, found), null, null);
    }

    @Override
    public PollResult poll(Handle handle) {
        synchronized (lock) {
            String id = handle == null ? null : handle.id();
            if (id != null && id.startsWith(ASKED)) return pollAsked(id);
            Answer a = places.poll(id);
            PollStatus st = status(a.status);
            Object result = st == PollStatus.OK ? result(kinds.get(id), a.result) : null;
            if (st != PollStatus.PENDING && st != PollStatus.OK && st != PollStatus.NONE) kinds.remove(id);
            Progress progress = st == PollStatus.PENDING && a.progressDone >= 0 ? new Progress(a.progressDone, a.progressTotal) : null;
            return new PollResult(st, result, a.reason, a.field, progress, st == PollStatus.NONE ? a.why : null,
                st == PollStatus.NONE ? a.surveyed : -1);
        }
    }

    @Override
    public boolean registerHuntStarter(HuntStarter starter) {
        synchronized (lock) {
            return core.huntStarter.register(places.modId, starter);
        }
    }

    @Override
    public void unregisterHuntStarter(HuntStarter starter) {
        synchronized (lock) {
            core.huntStarter.unregister(starter);
        }
    }

    @Override
    public void cancel(Handle handle) {
        synchronized (lock) {
            if (handle == null) return;
            if (handle.id() != null && handle.id().startsWith(ASKED)) {
                asked.remove(handle.id());
                return;
            }
            places.cancel(handle.id());
            kinds.remove(handle.id());
        }
    }
}
