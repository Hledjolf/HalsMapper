package halsmapper.core.geom;

/** A whole-block position. Immutable; usable as a map key. */
public final class Pos implements Comparable<Pos> {
    public final int x;
    public final int y;
    public final int z;

    public Pos(int x, int y, int z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public Pos offset(int dx, int dy, int dz) {
        return new Pos(x + dx, y + dy, z + dz);
    }

    /** Squared straight-line distance, exact in a long. */
    public long dist2(Pos o) {
        long dx = x - o.x, dy = y - o.y, dz = z - o.z;
        return dx * dx + dy * dy + dz * dz;
    }

    /** Straight-line distance rounded to the nearest whole block (paces). */
    public int distance(Pos o) {
        return (int) Math.round(Math.sqrt((double) dist2(o)));
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Pos)) return false;
        Pos p = (Pos) o;
        return p.x == x && p.y == y && p.z == z;
    }

    @Override
    public int hashCode() {
        return (x * 31 + y) * 31 + z;
    }

    /** Order: y, then z, then x. Deterministic, for sorted output. */
    @Override
    public int compareTo(Pos o) {
        if (y != o.y) return Integer.compare(y, o.y);
        if (z != o.z) return Integer.compare(z, o.z);
        return Integer.compare(x, o.x);
    }

    @Override
    public String toString() {
        return x + "," + y + "," + z;
    }
}
