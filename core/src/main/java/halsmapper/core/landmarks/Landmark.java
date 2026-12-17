package halsmapper.core.landmarks;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;

/**
 * An issued landmark (V1.1 §2.9.7): kept for good in the world's landmark book, with its described names, current and
 * past (§2.9.7a). A landmark that's gone is {@link #destroyed}, never deleted.
 */
public final class Landmark {
    /** One described name, as KnowItAll's name history has them (its contract §12.7). */
    public static final class Name {
        /** {@code n1}, {@code n2}, ... in this landmark. */
        public final String id;
        /** {@code north}, {@code upper}, {@code another}, ...: a {@code landmark.comparative.*} key's last part; null for none. */
        public final String comparative;
        /** {@code ruined}, {@code flooded}; null for none. */
        public final String state;
        public final String noun;
        /** The landmark this one's comparative is relative to, or null. */
        public final String refersTo;
        public final long from;
        public long until;
        public String supersededBy;
        public String why;

        public Name(String id, String comparative, String state, String noun, String refersTo, long from) {
            this.id = id;
            this.comparative = comparative;
            this.state = state;
            this.noun = noun;
            this.refersTo = refersTo;
            this.from = from;
        }

        public boolean current() {
            return supersededBy == null;
        }

        /** The phrase without the comparative: what makes two places "the same name". */
        String phrase() {
            return (state == null ? "" : state + " ") + noun;
        }
    }

    public final String id;
    public final String kind;
    public final Pos pos;
    public final Box bounds = new Box();
    public final double score;
    /** 2 or 3. */
    public int level;
    public String prefab;
    /** Whether it's "ruined" now, with hysteresis (§2.9.7a). */
    public boolean ruined;
    public boolean flooded;
    public boolean destroyed;
    /** Under the ground, at the surface, or not known (null: from before 1.1.0+dev.264). */
    public Boolean underground;
    /** One of the kinds that's always a landmark: it never holds another back. */
    public boolean always;
    /**
     * Proscenium's locale for its placement, once Proscenium has registered it as a place (V1.1 §2.9.11 e): then
     * KnowItAll hears of it on Proscenium's subject, not ours. Null when it has none, or no prefab.
     */
    public String locale;
    public final List<Name> names = new ArrayList<>();

    public Landmark(String id, String kind, Pos pos, double score, int level) {
        this.id = id;
        this.kind = kind;
        this.pos = pos;
        this.score = score;
        this.level = level;
    }

    /** The current described name. */
    public Name name() {
        for (int i = names.size() - 1; i >= 0; i--) if (names.get(i).current()) return names.get(i);
        return null;
    }

    @Override
    public String toString() {
        return id + " level " + level;
    }
}
