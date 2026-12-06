package halsmapper.core.places;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.find.EntitySource;
import halsmapper.core.find.Finder;
import halsmapper.core.find.FinderJob;
import halsmapper.core.find.FinderKind;
import halsmapper.core.find.FinderQuery;
import halsmapper.core.find.FinderRow;
import halsmapper.core.find.MobFinder;
import halsmapper.core.geom.Pos;
import halsmapper.core.inventory.Inventory;
import halsmapper.core.lang.Lang;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.scan.Clock;
import halsmapper.core.scan.ScanJob;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code findNearest} (contract §5a) over Hal's Mapper's finders (V1.0 §3): one {@link FinderJob} per
 * {@code what} entry (one for {@code any}), rows merged, cut to the radius, nearest first. Veins, pools and groups
 * come merged as the finders merge them. {@code mob} is live: one step, through the {@link Mobs} port.
 */
public final class FinderNearestSearch implements Searches.NearestSearch {
    /** Port: each world's chunk inventory (the finders scan through it and cache in it). */
    public interface Inventories {
        Inventory inventory(String world, ChunkSource src);

        /** Optional: refreshes a chunk's spawners or prefab hits as the scan touches it. */
        default ScanJob.Listener hook(String world, FinderKind kind) {
            return null;
        }

        /** True when {@link #refreshSpawners} reads the world's live spawn markers. */
        default boolean liveSpawners() {
            return false;
        }

        /**
         * Puts the world's spawn markers, as they are now, in the records of these chunks (QG-087: without it only an
         * operator's {@code /hm find spawner} ever did). Called on the world's thread, before a spawner search reads them.
         */
        default void refreshSpawners(String world, int cx0, int cz0, int cx1, int cz1) {
        }
    }

    /** Port: live mobs in a world; null when the world has none to report. */
    public interface Mobs {
        EntitySource mobs(String world);
    }

    /** How near a node must be to be named as the result's {@code site}. */
    public static final int SITE_WITHIN = 32;
    /** How far {@code standAt} may be from the found thing (contract §5a). */
    public static final int STAND_WITHIN = 3;

    private final Inventories inventories;
    private final Mobs mobs;
    private final Clock clock;
    private final Lang lang;
    private final NetworkSiteSearch.Cache cache;

    /** {@code mobs} and {@code cache} may be null (then no {@code mob} kind, and no {@code site} in results). */
    public FinderNearestSearch(Inventories inventories, Mobs mobs, Clock clock, Lang lang, NetworkSiteSearch.Cache cache) {
        this.inventories = inventories;
        this.mobs = mobs;
        this.clock = clock;
        this.lang = lang;
        this.cache = cache;
    }

    @Override
    public List<String> kinds() {
        List<String> k = new ArrayList<>(List.of("ore", "block", "fluid"));
        if (mobs != null) k.add("mob");
        k.add("spawner");
        return k;
    }

    @Override
    public boolean liveSpawners() {
        return inventories.liveSpawners();
    }

    static FinderKind finderKind(String kind) {
        switch (kind) {
            case "ore": return FinderKind.ORE;
            case "block": return FinderKind.STONE;
            case "fluid": return FinderKind.FLUID;
            case "mob": return FinderKind.MOB;
            default: return FinderKind.SPAWNER;
        }
    }

    /** True when some id this world knows answers {@code what} (contract §5a: unknown ids are badArgument). */
    static boolean known(ChunkSource src, String kind, String what) {
        if ("any".equals(what)) return true;
        if ("ore".equals(kind) || "block".equals(kind)) {
            BlockTable t = src.blocks();
            for (int id = 0; id < t.size(); id++) {
                BlockInfo b = t.get(id);
                if (b.id < 0) continue;
                if (NearestQuery.answers(what, b.key, b.cls.id())) return true;
            }
            return false;
        }
        if ("fluid".equals(kind)) {
            NameTable f = src.fluids();
            for (int id = 1; id < f.size(); id++) {
                if (NearestQuery.answers(what, f.key(id), null)) return true;
            }
            return false;
        }
        return true; // NPC roles and spawn marker ids aren't listed anywhere the core can check.
    }

    @Override
    public PlaceJob start(ChunkSource world, WorldPos near, NearestQuery q) {
        if (!kinds().contains(q.kind)) return null;
        for (String w : q.what) {
            if (!known(world, q.kind, w)) return null;
        }
        return new Job(world, near, q);
    }

    private final class Job implements PlaceJob {
        private final ChunkSource src;
        private final WorldPos near;
        private final NearestQuery q;
        private final List<String> whats = new ArrayList<>();
        private final List<FinderRow> rows = new ArrayList<>();
        private int at;
        private FinderJob running;
        private List<Object> result;
        private boolean fresh;

        Job(ChunkSource src, WorldPos near, NearestQuery q) {
            this.src = src;
            this.near = near;
            this.q = q;
            if (q.any()) whats.add("any");
            else whats.addAll(q.what);
        }

        private FinderQuery query(String what) {
            int size = src.sectionSize();
            int chunks = (q.radius + size - 1) / size;
            FinderQuery f = new FinderQuery(finderKind(q.kind), what, near.pos()).radius(chunks).bands(chunks, chunks);
            f.waitForUnloaded = false;
            if (!q.exposed) {
                f.all();
                f.asOperator();
            }
            return f;
        }

        @Override
        public Status step(Slice slice) {
            if (!fresh) {
                fresh = true;
                if ("spawner".equals(q.kind)) {
                    int size = src.sectionSize(), r = (q.radius + size - 1) / size;
                    int cx = Math.floorDiv(near.x, size), cz = Math.floorDiv(near.z, size);
                    inventories.refreshSpawners(near.world, cx - r, cz - r, cx + r, cz + r);
                }
            }
            while (at < whats.size()) {
                FinderQuery fq = query(whats.get(at));
                if ("mob".equals(q.kind)) {
                    EntitySource es = mobs.mobs(near.world);
                    if (es != null) rows.addAll(MobFinder.find(fq, es, q.radius, src.sectionSize(), lang));
                    at++;
                    slice.progress(at, whats.size());
                    if (slice.expired()) return Status.CONTINUE;
                    continue;
                }
                if (running == null) {
                    Finder f = FinderJob.finderFor(fq, src, lang);
                    Inventory inv = inventories.inventory(near.world, src);
                    running = new FinderJob(fq, f, src, inv, clock, inventories.hook(near.world, fq.kind));
                }
                Status s = running.step(slice);
                if (s == Status.FAILED) return Status.FAILED;
                if (s == Status.CONTINUE || s == Status.COMPUTE) return s;
                rows.addAll(running.rows());
                running = null;
                at++;
                if (slice.expired()) return at < whats.size() ? Status.CONTINUE : finish();
            }
            return finish();
        }

        /** The scan's summaries computed on a worker (V1.1 §2.9.3), passed through. */
        @Override
        public java.util.function.Supplier<Object> computation() {
            return running == null ? null : running.computation();
        }

        private Status finish() {
            BlockTable t = src.blocks();
            List<FinderRow> keep = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            boolean filter = !q.any() && !"mob".equals(q.kind) && !"spawner".equals(q.kind);
            for (FinderRow r : rows) {
                if (r.distance > q.radius) continue;
                if (filter && !answersAny(r.key, t)) continue;
                if (!seen.add(r.key + "@" + r.pos)) continue;
                keep.add(r);
            }
            keep.sort((a, b) -> {
                if (a.distance != b.distance) return Integer.compare(a.distance, b.distance);
                int c = a.pos.compareTo(b.pos);
                return c != 0 ? c : a.key.compareTo(b.key);
            });
            WorldView view = new WorldView(src);
            Network net = cache == null ? null : cache.get(near.world);
            result = new ArrayList<>();
            for (int i = 0; i < keep.size() && i < q.limit; i++) {
                FinderRow r = keep.get(i);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("kind", q.kind);
                m.put("pos", WorldPos.of(near.world, r.pos).toJson());
                Pos stand = standAt(view, r.pos);
                if (stand != null) m.put("standAt", WorldPos.of(near.world, stand).toJson());
                m.put("ref", r.key);
                m.put("count", (long) r.count);
                String site = nearestSite(net, r.pos);
                if (site != null) m.put("site", site);
                m.put("distance", (long) r.distance);
                result.add(m);
            }
            return Status.DONE;
        }

        private boolean answersAny(String key, BlockTable t) {
            BlockInfo b = t.byKey(key);
            String cls = b == null ? null : b.cls.id();
            for (String w : q.what) {
                if (NearestQuery.answers(w, key, cls)) return true;
            }
            return false;
        }

        @Override
        public Object result() {
            return result;
        }
    }

    /** An open cell with a movement-blocking cell below it, within {@link #STAND_WITHIN} blocks; nearest, then by position. */
    static Pos standAt(WorldView v, Pos p) {
        Pos best = null;
        long bestD = Long.MAX_VALUE;
        int r = STAND_WITHIN;
        for (int dy = -r; dy <= r; dy++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    int x = p.x + dx, y = p.y + dy, z = p.z + dz;
                    if (!v.isOpen(x, y, z) || !v.isOpen(x, y + 1, z) || !v.isFilled(x, y - 1, z)) continue;
                    Pos c = new Pos(x, y, z);
                    long d = c.dist2(p);
                    if (d < bestD || (d == bestD && c.compareTo(best) < 0)) {
                        best = c;
                        bestD = d;
                    }
                }
            }
        }
        return best;
    }

    static String nearestSite(Network net, Pos p) {
        if (net == null) return null;
        Node best = null;
        long bestD = (long) SITE_WITHIN * SITE_WITHIN;
        for (Node n : net.nodes()) {
            long d = n.pos.dist2(p);
            if (d <= bestD && (best == null || d < bestD || (d == bestD && n.id.compareTo(best.id) < 0))) {
                best = n;
                bestD = d;
            }
        }
        return best == null ? null : best.id;
    }
}
