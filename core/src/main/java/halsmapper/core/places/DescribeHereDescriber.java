package halsmapper.core.places;

import halsmapper.core.lang.Lang;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.space.DescribeHere;
import halsmapper.core.space.Heights;
import halsmapper.core.work.Slice;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code describeSite} by "Describe here" (V1.0 §7): the open space at the site's position, styles
 * {@code detailed} and {@code terse}. A site id isn't needed: the position is what's described (contract §4: the
 * caller keeps the position, and stale ids re-find from it).
 */
public final class DescribeHereDescriber implements Searches.SiteDescriber {
    /** Port: the words for a player (their language), or the server's when the player is null. */
    public interface Langs {
        Lang forPlayer(String player);
    }

    /** Port: the region's exposed-block histogram around a position (the inventory's); an empty map if none. */
    public interface Regions {
        Map<String, Integer> exposedAround(String world, int x, int z);
    }

    private final Langs langs;
    private final Regions regions;

    public DescribeHereDescriber(Langs langs, Regions regions) {
        this.langs = langs;
        this.regions = regions;
    }

    @Override
    public List<String> styles() {
        return List.of("detailed", "terse");
    }

    @Override
    public PlaceJob start(ChunkSource world, String siteId, WorldPos pos, String style, String forPlayer) {
        return new PlaceJob() {
            private Object result;

            @Override
            public Status step(Slice slice) {
                Lang lang = langs.forPlayer(forPlayer);
                Map<String, Integer> region = regions == null ? new LinkedHashMap<>() : regions.exposedAround(pos.world, pos.x, pos.z);
                DescribeHere.Description d = DescribeHere.describe(new Heights(new WorldView(world)), pos.pos(), region, lang, style);
                if (d == null) return Status.DONE;
                Map<String, Object> text = new LinkedHashMap<>();
                text.put("text", d.text);
                text.put("lang", lang.lang());
                List<Object> facts = new ArrayList<>();
                for (DescribeHere.Fact f : d.facts) {
                    Map<String, Object> fm = new LinkedHashMap<>();
                    fm.put("kind", f.kind);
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
