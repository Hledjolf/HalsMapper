package halsmapper.core.describe;

/** One thing worth saying about a place, with its salience score (design V1.1 §4.1). */
public final class Fact implements Comparable<Fact> {
    public enum Kind { SHAPE, BLOCK, POOL, FURNISHING, LANDMARK, SPAWNER, PREFAB }

    public final Kind kind;
    /** Block, fluid or spawner key; the node type for SHAPE. */
    public final String key;
    public final int count;
    public final double score;
    /** BLOCK facts: the wall it's in ("north", "floor", "ceiling"), or null when not known. */
    public final String wall;
    /** Its place in {@link DescriberConfig#tiers}: a lower one comes first, whatever the scores. */
    public final int tier;

    public Fact(Kind kind, String key, int count, double score, String wall) {
        this(kind, key, count, score, wall, 0);
    }

    public Fact(Kind kind, String key, int count, double score, String wall, int tier) {
        this.tier = tier;
        this.kind = kind;
        this.key = key;
        this.count = count;
        this.score = score;
        this.wall = wall;
    }

    /** First tier first, then highest score; ties by key, then kind. */
    @Override
    public int compareTo(Fact o) {
        int c = Integer.compare(tier, o.tier);
        if (c != 0) return c;
        c = Double.compare(o.score, score);
        if (c != 0) return c;
        c = key.compareTo(o.key);
        if (c != 0) return c;
        return kind.compareTo(o.kind);
    }

    @Override
    public String toString() {
        return kind + ":" + key + "x" + count + "=" + score;
    }
}
