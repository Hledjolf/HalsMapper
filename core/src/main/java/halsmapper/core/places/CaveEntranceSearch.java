package halsmapper.core.places;

import halsmapper.core.markers.WorldPos;
import halsmapper.core.space.CaveEntranceFinder;
import halsmapper.core.space.SpaceFacts;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code findSites} for {@code caveEntrance} (contract §4, V1.0 §7.1), over {@link CaveEntranceFinder}. Honours
 * {@code radius}, {@code limit}, {@code provisional}, and checks {@code contains}, {@code excludes} and
 * {@code dry} against the covered space behind the mouth. {@code depth} is ignored (the contract says so);
 * {@code fromEntrance} keeps an entrance only when its range allows 0.
 */
public final class CaveEntranceSearch implements Searches.SiteSearch {
    @Override
    public List<String> kinds() {
        return List.of("caveEntrance");
    }

    @Override
    public PlaceJob start(ChunkSource world, WorldPos near, SiteQuery q) {
        return new Job(world, near, q);
    }

    static boolean passes(SpaceFacts f, SiteQuery q) {
        if (q.dry && !f.dry()) return false;
        if (q.contains.given) {
            if (!q.contains.blockClass.isEmpty() && !anyClass(f, q.contains.blockClass)) return false;
            if (!q.contains.block.isEmpty() && !anyBlock(f, q.contains.block)) return false;
            if (!q.contains.fluid.isEmpty() && !anyFluid(f, q.contains.fluid)) return false;
        }
        if (q.excludes.given) {
            if (anyClass(f, q.excludes.blockClass) || anyBlock(f, q.excludes.block) || anyFluid(f, q.excludes.fluid)) return false;
        }
        return true;
    }

    private static boolean anyClass(SpaceFacts f, List<String> l) {
        for (String s : l) {
            if (f.hasClass(s)) return true;
        }
        return false;
    }

    private static boolean anyBlock(SpaceFacts f, List<String> l) {
        for (String s : l) {
            if (f.hasBlock(s)) return true;
        }
        return false;
    }

    private static boolean anyFluid(SpaceFacts f, List<String> l) {
        for (String s : l) {
            if (f.hasFluid(s)) return true;
        }
        return false;
    }

    private static final class Job implements PlaceJob {
        private final String world;
        private final int size;
        private final CaveEntranceFinder finder;
        private final boolean fromOk;
        private List<Object> result;
        private final int minDistance, limit;
        private final SiteQuery q;

        Job(ChunkSource src, WorldPos near, SiteQuery q) {
            this.q = q;
            this.minDistance = q.minDistance;
            this.limit = q.limit;
            this.world = near.world;
            this.size = src.sectionSize();
            this.fromOk = (q.fromMin == null || q.fromMin <= 0) && (q.fromMax == null || q.fromMax >= 0);
            // With minDistance (contract 0.6) or awayFrom (amended, HM-D048) some may be skipped: ask the finder for
            // more, cut after.
            this.finder = new CaveEntranceFinder(new WorldView(src), near.pos(), q.radius,
                q.minDistance > 0 || !q.awayFrom.isEmpty() ? Math.min(q.limit + 20, 40) : q.limit, q.provisional,
                f -> passes(f, q));
        }

        @Override
        public Status step(Slice slice) {
            if (!fromOk) {
                result = new ArrayList<>();
                return Status.DONE;
            }
            Status s = finder.step(slice);
            if (s == Status.DONE) {
                result = new ArrayList<>();
                for (CaveEntranceFinder.Entrance e : finder.results()) {
                    if (e.distance < minDistance) continue;
                    if (q.keptAway(world, e.pos)) continue;
                    if (result.size() >= limit) break;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("pos", WorldPos.of(world, e.pos).toJson());
                    m.put("kind", "caveEntrance");
                    m.put("site", e.siteId(world, size));
                    m.put("depth", 0L);
                    m.put("distance", (long) e.distance);
                    m.put("provisional", e.provisional);
                    result.add(m);
                }
            }
            return s;
        }

        @Override
        public Object result() {
            return result;
        }
    }
}
