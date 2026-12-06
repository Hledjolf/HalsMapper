package halsmapper.core.places;

import halsmapper.core.markers.WorldPos;
import halsmapper.core.world.ChunkSource;

import java.util.List;

/**
 * What the places layer dispatches to. Each part of Hal's Mapper that answers a contract call registers one with
 * {@link PlacesCore}; a call with nothing registered answers {@code notAvailable}.
 */
public final class Searches {
    private Searches() {}

    /** Port: worlds by name. Null when the world isn't loaded. */
    public interface Worlds {
        ChunkSource world(String name);
    }

    /** {@code findSites} for some kinds (contract §4). */
    public interface SiteSearch {
        /** The kinds it answers, e.g. {@code caveEntrance}. */
        List<String> kinds();

        /** True when it can honour {@code reachable: true} (needs the network). */
        default boolean reachable() {
            return false;
        }

        PlaceJob start(ChunkSource world, WorldPos near, SiteQuery query);
    }

    /** {@code findPrefabs} (contract §5). */
    public interface PrefabSearch {
        PlaceJob start(ChunkSource world, WorldPos near, PrefabSpec query);
    }

    /** {@code describeSite} (contract §6). {@code siteId} may be null (describe the space at {@code pos}). */
    public interface SiteDescriber {
        List<String> styles();

        PlaceJob start(ChunkSource world, String siteId, WorldPos pos, String style, String forPlayer);
    }

    /** {@code describeRoute} (contract §6). */
    public interface RouteDescriber {
        List<String> styles();

        PlaceJob start(ChunkSource world, WorldPos from, String toSiteId, WorldPos to, String style, String forPlayer);
    }

    /** {@code findNearest} (contract §5a): Hal's Mapper's finders through the contract. */
    public interface NearestSearch {
        /** The kinds it answers now: some of {@code ore}, {@code block}, {@code fluid}, {@code mob}, {@code spawner}. */
        List<String> kinds();

        /** {@code kind: spawner} reads the world's spawn markers as they are now (1.0.2, QG-087). */
        default boolean liveSpawners() {
            return false;
        }

        /**
         * Null when {@code what} names nothing this world knows (the call then fails {@code badArgument}, field
         * {@code query.what}); otherwise the job.
         */
        PlaceJob start(ChunkSource world, WorldPos near, NearestQuery query);
    }

    /** {@code findRoute} (contract §6a): a route as positions, no words. */
    public interface RouteSearch {
        PlaceJob start(ChunkSource world, WorldPos from, String toSiteId, WorldPos to, RouteQuery query);
    }

    /** {@code suggestMark} (contract §6b), at once. */
    public interface MarkSuggester {
        /** A block id, or null when every mark occurs near the site or the site isn't surveyed (loaded). */
        String suggest(ChunkSource world, String siteId, WorldPos pos);

        /** With a style (contract 0.6): {@code unusual} or {@code quiet}; null for any other. */
        default String suggest(ChunkSource world, String siteId, WorldPos pos, String style) {
            return "unusual".equals(style) ? suggest(world, siteId, pos) : null;
        }
    }
}
