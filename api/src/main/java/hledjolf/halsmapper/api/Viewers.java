package hledjolf.halsmapper.api;

import java.util.List;
import java.util.UUID;

/** Who sees a marker: a list of players, operators, or everyone (contract §1.3). */
public record Viewers(List<UUID> players, boolean ops, boolean all) {
    public Viewers {
        players = players == null ? List.of() : List.copyOf(players);
    }

    public static Viewers players(List<UUID> players) {
        return new Viewers(players, false, false);
    }

    public static Viewers player(UUID player) {
        return new Viewers(List.of(player), false, false);
    }

    public static Viewers operators() {
        return new Viewers(List.of(), true, false);
    }

    public static Viewers everyone() {
        return new Viewers(List.of(), false, true);
    }
}
