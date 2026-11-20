package halsmapper.core.places;

import halsmapper.core.geom.Pos;
import halsmapper.core.hunt.HuntSettings;
import halsmapper.core.hunt.TreasurePlacer;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Node;
import halsmapper.core.path.RouteShape;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

/**
 * {@code suggestMark} (contract §6b): the first entry of {@code huntmarks.json} that doesn't occur within
 * {@link HuntSettings#markClear} blocks of the site, the same choice the Treasure Hunt makes for Medium's mark.
 * The site is a node of the {@link NetworkSiteSearch.Cache} when its id is there, otherwise its position. Null when
 * the site's chunk isn't loaded (not surveyed) or every mark occurs nearby.
 */
public final class HuntMarkSuggester implements Searches.MarkSuggester {
    private final HuntSettings settings;
    private final NetworkSiteSearch.Cache cache;

    /** {@code cache} may be null. */
    public HuntMarkSuggester(HuntSettings settings, NetworkSiteSearch.Cache cache) {
        this.settings = settings;
        this.cache = cache;
    }

    @Override
    public String suggest(ChunkSource world, String siteId, WorldPos pos, String style) {
        if ("unusual".equals(style)) return suggest(world, siteId, pos);
        if (!"quiet".equals(style)) return null;
        // Hard's quiet mark (V1.2 §2.6): the quiet list, checked over its own clearance.
        HuntSettings q = settings.copy();
        q.marks.clear();
        q.marks.addAll(settings.quiet);
        q.markClear = settings.quietClear;
        return new HuntMarkSuggester(q, cache).suggest(world, siteId, pos);
    }

    @Override
    public String suggest(ChunkSource world, String siteId, WorldPos pos) {
        Node n = cache == null ? null : cache.node(siteId);
        Pos at = n != null ? RouteShape.spot(n) : pos == null ? null : pos.pos();
        if (at == null) return null;
        int size = world.sectionSize();
        int r = settings.markClear;
        for (int cz = Math.floorDiv(at.z - r, size); cz <= Math.floorDiv(at.z + r, size); cz++) {
            for (int cx = Math.floorDiv(at.x - r, size); cx <= Math.floorDiv(at.x + r, size); cx++) {
                if (!world.isLoaded(cx, cz)) return null;
            }
        }
        return TreasurePlacer.mark(new WorldView(world), at, settings, world.blocks());
    }
}
