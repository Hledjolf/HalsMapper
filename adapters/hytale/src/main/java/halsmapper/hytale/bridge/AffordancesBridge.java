package halsmapper.hytale.bridge;

import customaffordances.core.outcome.Outcome;
import customaffordances.hytale.api.CustomAffordancesApi;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Hal's Mapper's outcome in CustomAffordances' table (HM-D087, CA-D061): {@code Hledjolf:HalsMapper/treasure_map} starts
 * the Treasure Map on Easy for whoever searched, as {@code /hm treasure} does. "An Old Map" (V1.2 §2.10.2) binds it to
 * bookshelves. Every reference to CustomAffordances is in this class, touched only once it's loaded.
 */
public final class AffordancesBridge {
    public static final String TREASURE_MAP = "Hledjolf:HalsMapper/treasure_map";

    private AffordancesBridge() {}

    /**
     * {@code start}: starts the Treasure Map for a player's UUID on a mode, on the world's thread, without waiting; null
     * when it started, else why not. Says false when CustomAffordances has no outcomes here.
     */
    public static boolean install(Function<String, String> start, Consumer<String> warn) {
        if (!CustomAffordancesApi.capabilities().contains("outcomes")) {
            warn.accept("CustomAffordances has no outcomes here: no folded map behind the books");
            return false;
        }
        boolean ok = CustomAffordancesApi.registerOutcome(TREASURE_MAP, new Outcome() {
            @Override
            public Result run(Context c) {
                if (c.actor == null) return Result.nothing();
                String refused = start.apply(c.actor);
                return refused == null ? Result.ok("halsmapper.affordance.treasure_map") : Result.failed(refused);
            }
        });
        if (!ok) warn.accept("CustomAffordances refused the outcome " + TREASURE_MAP);
        return ok;
    }
}
