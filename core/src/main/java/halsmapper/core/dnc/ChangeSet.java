package halsmapper.core.dnc;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Every changed cell found in an area. It holds only what is there now (the new block or fluid), never what
 * was there before (design decision 2). 1.1's room analyzer reads {@link #isBuilt} (V1.1 §2.6: placed cells
 * count as built whatever their class).
 */
public final class ChangeSet {
    /** One changed cell. {@code newId} is the live block id (or fluid id for the fluid kinds); 0 when removed. */
    public static final class Change implements Comparable<Change> {
        public final int x;
        public final int y;
        public final int z;
        public final CellKind kind;
        public final int newId;

        public Change(int x, int y, int z, CellKind kind, int newId) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.kind = kind;
            this.newId = newId;
        }

        public Pos pos() {
            return new Pos(x, y, z);
        }

        @Override
        public int compareTo(Change o) {
            if (y != o.y) return Integer.compare(y, o.y);
            if (z != o.z) return Integer.compare(z, o.z);
            return Integer.compare(x, o.x);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Change)) return false;
            Change c = (Change) o;
            return c.x == x && c.y == y && c.z == z && c.kind == kind && c.newId == newId;
        }

        @Override
        public int hashCode() {
            return ((x * 31 + y) * 31 + z) * 7 + kind.ordinal();
        }

        @Override
        public String toString() {
            return kind + "@" + x + "," + y + "," + z;
        }
    }

    private final List<Change> list = new ArrayList<>();
    private final Map<Long, Integer> index = new HashMap<>();

    /** Packs a position into a long: x and z 26 bits, y 12 bits, all signed. */
    public static long key(int x, int y, int z) {
        return ((long) (x & 0x3ffffff) << 38) | ((long) (z & 0x3ffffff) << 12) | (y & 0xfff);
    }

    /** Adds a change, replacing any earlier one for the same cell. */
    public void add(Change c) {
        long k = key(c.x, c.y, c.z);
        Integer at = index.get(k);
        if (at != null) {
            list.set(at, c);
        } else {
            index.put(k, list.size());
            list.add(c);
        }
    }

    /** The change at a cell, or null. */
    public Change at(int x, int y, int z) {
        Integer at = index.get(key(x, y, z));
        return at == null ? null : list.get(at);
    }

    /** Placed or replaced: a cell a player built. */
    public boolean isBuilt(int x, int y, int z) {
        Change c = at(x, y, z);
        return c != null && (c.kind == CellKind.PLACED || c.kind == CellKind.REPLACED);
    }

    public int size() {
        return list.size();
    }

    /** All changes in the order found. */
    public List<Change> all() {
        return Collections.unmodifiableList(list);
    }

    /** All changes sorted by y, z, x. */
    public List<Change> sorted() {
        List<Change> s = new ArrayList<>(list);
        Collections.sort(s);
        return s;
    }

    /** Positions of placed and replaced cells, sorted. */
    public List<Pos> builtCells() {
        List<Pos> out = new ArrayList<>();
        for (Change c : sorted()) {
            if (c.kind == CellKind.PLACED || c.kind == CellKind.REPLACED) out.add(c.pos());
        }
        return out;
    }
}
