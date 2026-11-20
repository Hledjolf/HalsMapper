package halsmapper.core.network;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Distance-field values and cell flags per section, for the sections analyzed so far. Each section's values
 * are exact (computed with a halo of cap/3 blocks), so the store comes out the same whatever order sections
 * were added in, which is what makes stitching exact (V1.1 §2.5).
 */
public final class FieldStore {
    /** Open: a player can be here (or the cell is read as open: unknown, or above the analyzed volume). */
    public static final int OPEN = 1;
    /** Not loaded. */
    public static final int UNKNOWN = 2;
    public static final int WET = 4;
    public static final int HAZARD = 8;
    /** Within the cap of an unknown cell: the value may still fall when the neighbour loads. */
    public static final int PROVISIONAL = 16;
    /** A climb-class block (ladder, vine) is here. */
    public static final int CLIMB = 32;
    /** In the analyzed volume (V1.1 §1: at or below ground + the surface band) and known. */
    public static final int VOLUME = 64;

    /** One section's values and flags, indexed like {@link halsmapper.core.world.SectionData}. */
    public static final class Section {
        public final int cx, sy, cz, size;
        public final byte[] value;
        public final byte[] flags;

        Section(int cx, int sy, int cz, int size) {
            this.cx = cx;
            this.sy = sy;
            this.cz = cz;
            this.size = size;
            value = new byte[size * size * size];
            flags = new byte[size * size * size];
        }

        public int index(int lx, int ly, int lz) {
            return (ly * size + lz) * size + lx;
        }
    }

    private final int size;
    private final Map<Long, Section> sections = new HashMap<>();

    public FieldStore(int sectionSize) {
        this.size = sectionSize;
    }

    public int sectionSize() {
        return size;
    }

    static long key(int cx, int sy, int cz) {
        return (((long) cx & 0x1fffff) << 42) | (((long) sy & 0x1fffff) << 21) | ((long) cz & 0x1fffff);
    }

    Section create(int cx, int sy, int cz) {
        Section s = new Section(cx, sy, cz, size);
        sections.put(key(cx, sy, cz), s);
        return s;
    }

    /** Adds a section computed elsewhere (a survey record's); its size must match. */
    void put(Section s) {
        if (s.size != size) throw new IllegalArgumentException("section size " + s.size + " != " + size);
        sections.put(key(s.cx, s.sy, s.cz), s);
    }

    /** True when any cell of the section is in the analyzed volume. */
    static boolean hasVolume(Section s) {
        for (byte f : s.flags) {
            if ((f & VOLUME) != 0) return true;
        }
        return false;
    }

    public Section get(int cx, int sy, int cz) {
        return sections.get(key(cx, sy, cz));
    }

    public boolean has(int cx, int sy, int cz) {
        return sections.containsKey(key(cx, sy, cz));
    }

    public void remove(int cx, int sy, int cz) {
        sections.remove(key(cx, sy, cz));
    }

    public int count() {
        return sections.size();
    }

    /** Sections in (sy, cz, cx) order. */
    public List<Section> sorted() {
        List<Section> out = new ArrayList<>(sections.values());
        Collections.sort(out, (a, b) -> a.sy != b.sy ? Integer.compare(a.sy, b.sy)
            : a.cz != b.cz ? Integer.compare(a.cz, b.cz) : Integer.compare(a.cx, b.cx));
        return out;
    }

    /** Field value at a world cell, or -1 when that section isn't in the store. */
    public int value(int x, int y, int z) {
        Section s = sections.get(key(Math.floorDiv(x, size), Math.floorDiv(y, size), Math.floorDiv(z, size)));
        if (s == null) return -1;
        return s.value[s.index(Math.floorMod(x, size), Math.floorMod(y, size), Math.floorMod(z, size))];
    }

    /** Flags at a world cell, or -1 when that section isn't in the store. */
    public int flags(int x, int y, int z) {
        Section s = sections.get(key(Math.floorDiv(x, size), Math.floorDiv(y, size), Math.floorDiv(z, size)));
        if (s == null) return -1;
        return s.flags[s.index(Math.floorMod(x, size), Math.floorMod(y, size), Math.floorMod(z, size))];
    }
}
