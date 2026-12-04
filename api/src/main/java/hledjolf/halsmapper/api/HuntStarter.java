package hledjolf.halsmapper.api;

/**
 * A quest mod's way to start the Treasure Map (contract 1.1, section 6c). Register one with
 * {@link Places#registerHuntStarter}; {@code /hm hunt} and {@code /hm treasure} call it on the World thread and need
 * the answer at once. One that throws, or takes over 1 second, counts as not started; it stays registered.
 */
public interface HuntStarter {
    /**
     * Start the Treasure Map quest for this player ({@code playerId}: the player's UUID, as text) in {@code mode}:
     * {@code easy} or {@code medium}.
     */
    StartResult startHunt(String playerId, String mode);
}
