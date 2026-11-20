package halsmapper.core.find;

import halsmapper.core.geom.Pos;

import java.util.List;

/** Port: live mobs near a point (design README §5, {@code EntitySource}). Not cached: mobs move. */
public interface EntitySource {
    /** Mobs within {@code radius} blocks of {@code centre}, in any order. */
    List<Sighting> mobs(Pos centre, int radius);

    final class Sighting {
        /** The NPC role, e.g. {@code Trork_Warrior}. */
        public final String role;
        /** Its family, e.g. {@code Trork}; null when unknown. */
        public final String family;
        public final Pos pos;

        public Sighting(String role, String family, Pos pos) {
            this.role = role;
            this.family = family;
            this.pos = pos;
        }
    }
}
