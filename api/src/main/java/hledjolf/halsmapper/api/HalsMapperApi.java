package hledjolf.halsmapper.api;

import java.util.Optional;
import java.util.function.Function;

/**
 * Where a mod gets its {@link Places} (contract §2). Hal's Mapper installs its factory at start and removes it at
 * shutdown; a consumer's stand-in can install its own in tests. Without either, {@link #places(String)} is empty.
 */
public final class HalsMapperApi {
    private static volatile Function<String, Places> factory;

    private HalsMapperApi() {}

    /** A {@link Places} bound to {@code modId} (the caller's own mod id, verbatim), or empty when none is installed. */
    public static Optional<Places> places(String modId) {
        Function<String, Places> f = factory;
        if (f == null || modId == null || modId.isEmpty()) return Optional.empty();
        return Optional.ofNullable(f.apply(modId));
    }

    /** Installs the factory (Hal's Mapper at start, or a stand-in). Replaces any earlier one. */
    public static void install(Function<String, Places> placesForMod) {
        factory = placesForMod;
    }

    /** Removes the factory (Hal's Mapper at shutdown). */
    public static void uninstall() {
        factory = null;
    }

    public static boolean installed() {
        return factory != null;
    }
}
