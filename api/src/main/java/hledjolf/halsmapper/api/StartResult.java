package hledjolf.halsmapper.api;

/**
 * What a {@link HuntStarter} did (contract 1.1, section 6c). {@code started}: the quest is in the player's Quest Log.
 * {@code message}: a line for the player, or null for Hal's Mapper's own.
 */
public record StartResult(boolean started, String message) {}
