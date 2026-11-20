package halsmapper.core.network;

import halsmapper.core.world.Heightmap;

import java.util.ArrayList;
import java.util.List;

/**
 * One chunk column's survey record (V1.1 §2.9.1, as built per HM-009 item 1): what is exact from the chunk plus
 * its 12-block halo, and nothing that depends on chunks farther away.
 *
 * <ul>
 *   <li><b>Field:</b> every section's distance values and cell flags (exact: the cap bounds every value's
 *       reach to the halo).</li>
 *   <li><b>Heights:</b> the chunk's {@code top} and {@code ground} per column.</li>
 *   <li><b>Shell:</b> the block of every open cell and of every cell next to one (six neighbours), with fluid
 *       and environment: everything the graph's attributes read (walls, floors, ceilings, linings).</li>
 *   <li><b>Content hashes</b> per section over block keys, to verify the record when the chunk loads
 *       (HM-009 item 2).</li>
 *   <li><b>Surface</b> (V1.1 §2.9.1, V1.2 §1.7): the overland cells of 8 x 8 columns in this chunk. With the
 *       heights above ({@code top}, {@code ground}), the fluid just above the ground per column, and the zone and
 *       biome per cell; null in a record read from an older file (it's surveyed again).</li>
 * </ul>
 *
 * Nodes and edges are not in the record: the graph-level rules (merging, growth, classification, pruning) reach
 * across chunks, so they run when records are stitched ({@link Stitcher}).
 */
public final class SurveyRecord {
    /** Bumped whenever what a record holds or how it's computed changes; older records are re-surveyed. */
    public static final int ANALYZER_VERSION = 4; // 2: dead-end rule; 3: merge ceiling, openings (2026-11-14); 4: tall hitboxes fill their cell (2026-11-17)

    public enum Source {
        /** Read from the loaded world. */
        LIVE,
        /** Rebuilt by the world generator, and since checked against the loaded chunk. */
        GENERATED,
        /** Rebuilt by the world generator; may have been edited before Hal's Mapper saw it (V1.1 §2.9.4). */
        GENERATED_UNVERIFIED;

        public String id() {
            switch (this) {
                case LIVE: return "live";
                case GENERATED: return "generated";
                default: return "generated-unverified";
            }
        }

        public static Source byId(String s) {
            for (Source x : values()) {
                if (x.id().equals(s)) return x;
            }
            return null;
        }
    }

    /** One section's shell: per cell, 0 = not shell, else 1 + an index into the record's palettes. */
    public static final class Shell {
        public final int sy;
        /** Block palette index + 1, or 0. */
        public final short[] block;
        /** Fluid palette index + 1, or 0 (shell cells only). */
        public final short[] fluid;
        /** Environment palette index + 1, or 0 (shell cells only). */
        public final short[] env;

        public Shell(int sy, int volume) {
            this.sy = sy;
            block = new short[volume];
            fluid = new short[volume];
            env = new short[volume];
        }
    }

    /**
     * The overland part (V1.2 §1.7): what overland legs read, so a hunt on surveyed ground reads no world. The
     * heights are the record's own ({@link SurveyRecord#heights}); this holds the rest, by stable keys only (fluid,
     * zone and biome names, never a boot's runtime ids).
     *
     * <ul>
     *   <li>{@code fluid}: per column, 1 + an index into {@link #keys} for the fluid in the cell just above
     *       {@code ground}, or 0 when it's dry (or the column has no ground);</li>
     *   <li>{@code zone}, {@code biome}: per cell of {@link #CELL} x {@link #CELL} columns, sampled at the cell's
     *       centre column, 1 + an index into {@link #keys}, or 0 for none. The survey fills the zone from the
     *       environment at the centre's ground; the game's generator, where there is one, then gives both
     *       ({@link SurfaceZones}).</li>
     * </ul>
     *
     * The features overland legs name (rivers, lakes, ridges, cliffs, forest edges, zone changes) are worked out
     * from these along a route, not stored; landmarks come from the generator's unique prefabs and the prefab index.
     */
    public static final class Surface {
        /** Columns per cell side (V1.2 §1.7). */
        public static final int CELL = 8;

        public final int size;
        /** Cells per side: size / CELL, rounded up. */
        public final int cells;
        public final List<String> keys = new ArrayList<>();
        public final short[] fluid;
        public final int[] zone;
        public final int[] biome;

        public Surface(int size) {
            this.size = size;
            this.cells = (size + CELL - 1) / CELL;
            fluid = new short[size * size];
            zone = new int[cells * cells];
            biome = new int[cells * cells];
        }

        /** The cell index of local column (lx, lz). */
        public int cell(int lx, int lz) {
            return (lz / CELL) * cells + lx / CELL;
        }

        /** The local column a cell is sampled at: its centre, kept inside the chunk. */
        public int centre(int c) {
            return Math.min(c * CELL + CELL / 2, size - 1);
        }

        public String fluidAt(int lx, int lz) {
            return key(fluid[lz * size + lx]);
        }

        public String zoneAt(int lx, int lz) {
            return key(zone[cell(lx, lz)]);
        }

        public String biomeAt(int lx, int lz) {
            return key(biome[cell(lx, lz)]);
        }

        private String key(int v) {
            return v == 0 ? null : keys.get(v - 1);
        }

        /** Sets a cell's zone and biome (the generator's answer), dropping keys nothing uses any more. */
        public void setZoneBiome(int c, String zoneKey, String biomeKey) {
            String[] fl = new String[fluid.length];
            for (int i = 0; i < fluid.length; i++) fl[i] = key(fluid[i]);
            String[] zs = new String[zone.length], bs = new String[biome.length];
            for (int i = 0; i < zone.length; i++) {
                zs[i] = key(zone[i]);
                bs[i] = key(biome[i]);
            }
            zs[c] = zoneKey;
            bs[c] = biomeKey;
            keys.clear();
            for (int i = 0; i < fluid.length; i++) fluid[i] = (short) index(fl[i]);
            for (int i = 0; i < zone.length; i++) {
                zone[i] = index(zs[i]);
                biome[i] = index(bs[i]);
            }
        }

        /** 1 + the key's index (added if new), or 0 for null. */
        public int index(String key) {
            if (key == null) return 0;
            int i = keys.indexOf(key);
            if (i < 0) {
                i = keys.size();
                keys.add(key);
            }
            return i + 1;
        }
    }

    public final int cx;
    public final int cz;
    public final int size;
    public final int minSection;
    public final int maxSection;
    public Source source;
    public int analyzer = ANALYZER_VERSION;
    /** Set by the store each time the record is replaced; the stitched cache keys on it. */
    public long version;
    /** Field sections, minSection..maxSection, in order. */
    public final List<FieldStore.Section> field = new ArrayList<>();
    public final Heightmap heights;
    public final List<String> blockKeys = new ArrayList<>();
    public final List<String> fluidKeys = new ArrayList<>();
    public final List<String> envKeys = new ArrayList<>();
    /** Sections that have shell cells, by sy ascending. */
    public final List<Shell> shells = new ArrayList<>();
    /** Two ints per section (hi, lo), minSection..maxSection: a hash over the section's block keys. */
    public final int[] hashes;
    /** The overland part; null in a record from an older file (V1.1 §2.9.1, "Surface"). */
    public Surface surface;
    /** Bit k set: neighbour k (see {@link #NEIGHBOURS}) was unknown when this was analyzed (provisional). */
    public int unknownNeighbours;

    /** The eight neighbours, as (dx, dz), for {@link #unknownNeighbours}. */
    public static final int[][] NEIGHBOURS = {{0, -1}, {1, -1}, {1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}};

    public SurveyRecord(int cx, int cz, int size, int minSection, int maxSection, Source source) {
        this.cx = cx;
        this.cz = cz;
        this.size = size;
        this.minSection = minSection;
        this.maxSection = maxSection;
        this.source = source;
        this.heights = new Heightmap(cx, cz, size);
        this.hashes = new int[2 * (maxSection - minSection + 1)];
    }

    /** A copy of the light parts (heights, hashes and surface shared, never edited once stored), no field or shell. */
    private SurveyRecord(SurveyRecord o) {
        this.cx = o.cx;
        this.cz = o.cz;
        this.size = o.size;
        this.minSection = o.minSection;
        this.maxSection = o.maxSection;
        this.source = o.source;
        this.analyzer = o.analyzer;
        this.version = o.version;
        this.heights = o.heights;
        this.hashes = o.hashes;
        this.surface = o.surface;
        this.unknownNeighbours = o.unknownNeighbours;
    }

    // ---------------------------------------------------------------------------------------------------
    // Packing: a stored record keeps its field, keys and shell as bytes (SurveyCodec's body), about 30 KB
    // instead of 1.6 MB of arrays; whoever needs the voxels (stitching) unpacks a copy.
    // ---------------------------------------------------------------------------------------------------

    /** The field, keys and shell as {@link SurveyCodec}'s body; null while they're held as arrays. */
    private byte[] body;

    public boolean isPacked() {
        return body != null;
    }

    /** The packed body, or null. */
    public byte[] body() {
        return body;
    }

    /** Takes a packed body (the codec, or {@link SurveyCodec.Packing}): the arrays are dropped. */
    void setBody(byte[] b) {
        body = b;
        field.clear();
        shells.clear();
        blockKeys.clear();
        fluidKeys.clear();
        envKeys.clear();
    }

    /** Packs this record in place (at once; {@link SurveyCodec.Packing} does it a section per grain). Returns it. */
    public SurveyRecord pack() {
        if (body == null) {
            SurveyCodec.Packing p = new SurveyCodec.Packing(this);
            while (!p.step()) {
                // a section per call
            }
        }
        return this;
    }

    /** This record with its field and shell as arrays: itself when not packed, else a fresh unpacked copy. */
    public SurveyRecord unpacked() {
        if (body == null) return this;
        SurveyCodec.Unpacking u = new SurveyCodec.Unpacking(this);
        while (!u.step()) {
            // a section per call
        }
        return u.record();
    }

    /** A copy of the light parts only, to unpack into. */
    SurveyRecord lightCopy() {
        return new SurveyRecord(this);
    }

    /** Estimated heap use, for the store's cap. */
    public long heapBytes() {
        long b = 160 + 8L * size * size + 4L * hashes.length;
        if (surface != null) b += 64 + 2L * surface.fluid.length + 8L * surface.zone.length + 48L * surface.keys.size();
        if (body != null) return b + 16 + body.length;
        int vol = size * size * size;
        b += 48L * (blockKeys.size() + fluidKeys.size() + envKeys.size());
        return b + field.size() * (2L * vol + 48) + shells.size() * (6L * vol + 64);
    }

    public Shell shell(int sy) {
        for (Shell s : shells) {
            if (s.sy == sy) return s;
        }
        return null;
    }

    public FieldStore.Section section(int sy) {
        int i = sy - minSection;
        return i < 0 || i >= field.size() ? null : field.get(i);
    }

    /** True when this record's field was computed with an unknown neighbour (V1.1 §2.5, provisional). */
    public boolean provisional() {
        return unknownNeighbours != 0;
    }

    @Override
    public String toString() {
        return "record " + cx + "," + cz + " " + source.id() + " v" + version;
    }
}
