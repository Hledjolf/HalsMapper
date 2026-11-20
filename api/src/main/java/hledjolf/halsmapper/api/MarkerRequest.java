package hledjolf.halsmapper.api;

import java.time.Instant;

/**
 * {@code addMarker}'s request (contract §3). {@code icon} null means {@code poi}; {@code shape} null means
 * {@code exact}; {@code radius} is whole blocks 8-256 and only used with {@code vague}; {@code expires} null means
 * until removed.
 */
public record MarkerRequest(String owner, Viewers viewers, Pos pos, String label, String icon, String shape,
                            int radius, Instant expires) {
    public static MarkerRequest exact(String owner, Viewers viewers, Pos pos, String label, String icon) {
        return new MarkerRequest(owner, viewers, pos, label, icon, "exact", 0, null);
    }

    public static MarkerRequest vague(String owner, Viewers viewers, Pos pos, String label, String icon, int radius) {
        return new MarkerRequest(owner, viewers, pos, label, icon, "vague", radius, null);
    }
}
