package halsmapper.core.places;

import java.util.function.Consumer;

/**
 * The {@code registerHuntStarter} slot (contract 1.1, section 6c): one starter, the first to register wins. A second
 * registration while one is held is refused, with one log line naming both mods; the same starter registering again
 * is a no-op. The slot frees when its starter unregisters, when its mod goes away, or at Hal's Mapper's shutdown.
 * Not thread-safe: callers hold the core's lock.
 *
 * @param <T> the starter's type (the API's {@code HuntStarter}; the core never sees it)
 */
public final class StarterSlot<T> {
    private final Consumer<String> log;
    private T starter;
    private String owner;

    public StarterSlot(Consumer<String> log) {
        this.log = log == null ? s -> {} : log;
    }

    /** True: {@code s} is the registered starter (now, or already). False: another mod's holds the slot. */
    public boolean register(String modId, T s) {
        if (s == null) return false;
        if (starter == null) {
            starter = s;
            owner = modId;
            log.accept("hunt starter registered by " + modId);
            return true;
        }
        if (starter == s) return true;
        log.accept("hunt starter from " + modId + " refused: " + owner + " registered one first");
        return false;
    }

    /** Frees the slot when {@code s} is the registered starter; otherwise nothing. */
    public void unregister(T s) {
        if (s == null || starter != s) return;
        log.accept("hunt starter unregistered by " + owner);
        starter = null;
        owner = null;
    }

    /** Frees the slot when {@code modId}'s starter holds it (that mod was disabled or unloaded). */
    public void dropOwner(String modId) {
        if (starter == null || modId == null || !modId.equals(owner)) return;
        log.accept("hunt starter dropped: " + modId + " went away");
        starter = null;
        owner = null;
    }

    /** At shutdown. */
    public void clear() {
        starter = null;
        owner = null;
    }

    /** The registered starter, or null. */
    public T get() {
        return starter;
    }

    /** The mod that registered it, or null. */
    public String owner() {
        return owner;
    }
}
