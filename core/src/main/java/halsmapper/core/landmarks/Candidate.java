package halsmapper.core.landmarks;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;

/**
 * Something that may become a landmark (V1.1 §2.9.7): where it is, what kind of thing, how recognizable (its score) and
 * the coarsest level it may be at. The words for its described name (§2.9.7a) come with it: a noun as a language key,
 * and what its state is now.
 */
public final class Candidate {
    /** Kinds, for the noun and for scoring. */
    public static final String MOUTH = "caveMouth", CAVERN = "cavern", PREFAB = "prefab", UNIQUE = "unique", SIDECAR = "sidecar",
        SET = "set";

    /** Stable however it was found: the same place gives the same id after a restart or a re-survey. */
    public final String id;
    public final String kind;
    public final Pos pos;
    /** Where it is: being inside counts as seeing it. Empty when it's just a spot. */
    public final Box bounds = new Box();
    /** Higher is more recognizable. Ties go to the smaller id. */
    public final double score;
    /** 2 or 3: the coarsest level it may be at. */
    public final int maxLevel;
    /** The noun: a language key ({@code landmark.noun.*} or {@code prefab.*}) or, from a sidecar, the mod's own key. */
    public final String noun;
    /** Percent of it still standing (a prefab's match); 100 when it can't be ruined. */
    public int integrity = 100;
    /** Its floor is mostly under water or lava. */
    public boolean flooded;
    /** The prefab it is, for Proscenium and the census; null for natural places. */
    public String prefab;
    /** Under the ground (true), at the surface (false), or not known (null): surface and underground never compete. */
    public Boolean underground;
    /** A kind that's always a level-2 landmark ({@code landmarks.json}'s {@code always}), and never holds another back. */
    public boolean always;
    /** Proscenium's locale, when it's known from the start (a set piece another mod registered); else null. */
    public String locale;

    public Candidate(String id, String kind, Pos pos, double score, int maxLevel, String noun) {
        this.id = id;
        this.kind = kind;
        this.pos = pos;
        this.score = score;
        this.maxLevel = maxLevel;
        this.noun = noun;
    }

    /** Whether it can be seen from afar: surface things and cave mouths count double at coarse levels (§2.9.7). */
    boolean steerBy() {
        return kind.equals(MOUTH) || kind.equals(UNIQUE) || kind.equals(SIDECAR);
    }

    double scoreAt(int level) {
        return level >= 2 && steerBy() ? score * 2 : score;
    }

    @Override
    public String toString() {
        return id + " (" + kind + ", " + score + ", up to " + maxLevel + ")";
    }
}
