package halsmapper.core.places;

import halsmapper.core.describe.Description;
import halsmapper.core.describe.Fact;
import halsmapper.core.describe.SiteContext;
import halsmapper.core.describe.SiteDescriber;
import halsmapper.core.lang.Lang;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Node;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code describeSite} (contract §6) by the 1.1 site describer when the site id names a node in the
 * {@link NetworkSiteSearch.Cache}; otherwise by "Describe here" at the position (stale ids re-find from the
 * position, contract §4). The language passed by {@link DescribeHereDescriber.Langs} must have the {@code site}
 * and {@code describe} areas loaded.
 */
public final class NetworkSiteDescriber implements Searches.SiteDescriber {
    private final NetworkSiteSearch.Cache cache;
    private final DescribeHereDescriber.Langs langs;
    private final DescribeHereDescriber.Regions regions;
    private final DescribeHereDescriber fallback;

    public NetworkSiteDescriber(NetworkSiteSearch.Cache cache, DescribeHereDescriber.Langs langs, DescribeHereDescriber.Regions regions) {
        this.cache = cache;
        this.langs = langs;
        this.regions = regions;
        this.fallback = new DescribeHereDescriber(langs, regions);
    }

    @Override
    public List<String> styles() {
        return List.of("detailed", "terse");
    }

    @Override
    public PlaceJob start(ChunkSource world, String siteId, WorldPos pos, String style, String forPlayer) {
        Node node = cache.node(siteId);
        if (node == null) return fallback.start(world, siteId, pos, style, forPlayer);
        return new PlaceJob() {
            private Object result;

            @Override
            public Status step(Slice slice) {
                Lang lang = langs.forPlayer(forPlayer);
                SiteContext ctx = new SiteContext();
                if (regions != null) ctx.region.putAll(regions.exposedAround(pos.world, node.pos.x, node.pos.z));
                Description d = new SiteDescriber(lang, world.blocks()).describe(node, ctx, style);
                Map<String, Object> text = new LinkedHashMap<>();
                text.put("text", d.text);
                text.put("lang", lang.lang());
                List<Object> facts = new ArrayList<>();
                for (Fact f : d.facts) {
                    Map<String, Object> fm = new LinkedHashMap<>();
                    fm.put("kind", f.kind.name().toLowerCase(Locale.ROOT));
                    fm.put("key", f.key);
                    facts.add(fm);
                }
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("text", text);
                r.put("facts", facts);
                result = r;
                return Status.DONE;
            }

            @Override
            public Object result() {
                return result;
            }
        };
    }
}
