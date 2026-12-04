package hledjolf.halsmapper.api;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The {@code halsmapper.places} contract (draft 0.4). Get one with {@link HalsMapperApi#places(String)}; it is bound
 * to that mod id. Every call is made on the world thread of the world it names (contract §1.5). Marker calls,
 * {@link #capabilities()} and {@link #suggestMark} answer at once; the rest return a {@link Handle} to {@link #poll}.
 * A handle with no progress for 30 s, or older than 5 minutes, ends {@code failed: timeout}; while it's pending,
 * {@link PollResult#progress()} says how far it got.
 */
public interface Places {
    String CONTRACT = "halsmapper.places";
    String VERSION = "1.1";

    Capabilities capabilities();

    MarkerResult addMarker(MarkerRequest request);

    /** Only a marker under this caller's own mod id. */
    boolean removeMarker(String markerId);

    /** {@code ownerPrefix} matches whole segments and must be under this caller's own mod id. */
    int removeByOwner(String ownerPrefix);

    List<MarkerInfo> listByOwner(String ownerPrefix);

    /** {@code query}: the keys of contract §4. Unknown keys fail with {@code badArgument}. */
    Handle findSites(Pos near, Map<String, Object> query);

    Handle findPrefabs(Pos near, PrefabQuery query);

    /**
     * {@code query}: the keys of contract §5a ({@code kind}, {@code what}, {@code radius}, {@code exposed},
     * {@code limit}). {@code what} may be an id prefix ending at an underscore: {@code Ore_Copper} answers
     * {@code Ore_Copper_Stone}, {@code Ore_Copper_Shale} and the like. Results: {@link PollResult#nearest()}.
     */
    Handle findNearest(Pos near, Map<String, Object> query);

    /**
     * {@code query}: the keys of contract §6a ({@code outward}, {@code checkpoints}, {@code noSwim},
     * {@code noHazard}, {@code maxLength}; from 0.6 {@code end}: {@code site} or {@code placement}, {@code mode}, and
     * {@code maxGap}: with {@code records} or a number, no two checkpoints more than that many paces apart along the
     * route, default 24, 0 = off; the cave mouth is always one; a stretch with no node in it gets {@code waypoint}
     * nodes, which have no site id), all optional; may be null. Result: {@link PollResult#route()}.
     */
    Handle findRoute(Pos from, SiteRef to, Map<String, Object> query);

    /** A block id to mark a buried treasure with (contract §6b), or empty: then pick your own. */
    Optional<String> suggestMark(SiteRef site);

    /**
     * As {@link #suggestMark(SiteRef)}, with {@code style}: {@code unusual} (the default: Medium's mark) or
     * {@code quiet} (Hard's: one block that fits the place but not the spot). Empty for an unknown style. Contract 0.6.
     */
    default Optional<String> suggestMark(SiteRef site, String style) {
        return "unusual".equals(style) ? suggestMark(site) : Optional.empty();
    }

    /** {@code style}: {@code detailed}, {@code terse} or {@code riddle}. {@code forPlayer} may be null. */
    Handle describeSite(SiteRef site, String style, UUID forPlayer);

    Handle describeRoute(Pos from, SiteRef to, String style, UUID forPlayer);

    PollResult poll(Handle handle);

    void cancel(Handle handle);

    /**
     * Contract 1.1, section 6c: offers {@code starter} for {@code /hm hunt} and {@code /hm treasure}. One starter; the
     * first to register wins. True: it's the registered one (now, or already). False: another mod's holds the slot
     * (Hal's Mapper logs both), or this install has no slot ({@link Capabilities#huntStarter()} false). Call
     * {@link #unregisterHuntStarter} in your mod's shutdown.
     */
    default boolean registerHuntStarter(HuntStarter starter) {
        return false;
    }

    /** Frees the slot when {@code starter} is the registered one; otherwise nothing. Contract 1.1. */
    default void unregisterHuntStarter(HuntStarter starter) {}
}
