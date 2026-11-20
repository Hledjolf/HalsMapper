package halsmapper.core.network;

import halsmapper.core.inventory.ByteReader;
import halsmapper.core.inventory.ByteWriter;

import java.util.ArrayList;
import java.util.List;

/**
 * The survey's region file, {@code network/<rx>_<rz>.hmn} (V1.1 §2.9.1): the build records of one 16 x 16-chunk
 * region. Little-endian, varints. The adapter may compress the whole file on top (it does: Deflate); this codec
 * stays plain.
 *
 * <p><b>Schema 3</b> (2026-11-11): an index first, so a reader can tell which chunks have records, and what each
 * needs, from the file's first few kilobytes; then each record's light part (heights, hashes, surface) and its
 * packed body (field, keys, shell), which the store keeps packed in memory ({@link SurveyRecord#isPacked}).
 *
 * <pre>
 * magic "HMN1", u16 schema 3, varint recordCount,
 * index, per record: i32 cx, i32 cz, u8 state (bits 0-1 source, bit 2 surface present), u8 unknownNeighbours,
 *   varint analyzer;
 * per record, in index order: u8 size, i16 minSection, i16 maxSection,
 *   heights: size*size top, then size*size ground, each an svarint difference from the column before (from 0),
 *   hashes: 2 * sections i32,
 *   surface: as schema 2 (below),
 *   varint bodyLength, body.
 * body: keys (varint n + strings) three times (blocks, fluids, environments), u8 sky value (the field's value at
 *   an open cell outside the analyzed volume: the cap), then per section, minSection..maxSection:
 *   flags: runs (varint run, u8 flags) over the section's cells in index order;
 *   values: varint byteLength, then bits (most significant first) for each open cell in the analyzed volume, in
 *     index order: d = predicted - value, where predicted is the least of (value + 3) over the cell's -x, -z and
 *     -y neighbours and (value + 4) over its (-x, -z) neighbour (a solid neighbour counts as value 0; a neighbour
 *     outside the section or open outside the volume doesn't count; none: 3), at most the sky value when it's
 *     above 0. d 0 = "0", 2 = "10", 1 = "1100", 3 = "1101", 4 = "1110", else "1111" + the value's 8 bits;
 *   value exceptions: varint n, per cell (varint index difference, u8 value) where a cell not open in the volume
 *     doesn't have its implied value (0 when not open, the sky value when open outside the volume);
 *   u8 shell present; if 1: the shell mask's differences from its prediction (an open cell in the volume, or a
 *     cell not open beside one, six neighbours, inside the section) as varint n + varint index differences; then,
 *     over the shell cells in index order: block runs of the open ones, block runs of the others (varint run,
 *     varint value), fluid runs, environment runs.
 * </pre>
 *
 * Every value is kept exactly; the predictions only make the common case short. Measured on a lived-in world
 * (2026-11-11, 4,174 records): schema 1 took 71.0 KB a record; schema 3 takes 23.3 KB plain (3.0 x smaller) and
 * 12.4 KB as the adapter writes it, compressed (5.7 x). The body is about 21 KB of that, plain: flags 8.9 KB,
 * values about 6 KB (25,000 open cells a record, about 2 bits each), shell about 5 KB, keys 1.1 KB.
 *
 * <p><b>Schemas 1 and 2</b> (run-length arrays, no index; schema 1 has no Surface part) still load: decoding packs
 * each record as it goes, so an old file never needs its records' arrays all at once. A schema-1 record has no
 * surface ({@code surface == null}), serves caves as before, and is surveyed again in the background. Decoding
 * returns null for a file that isn't one of these or is cut short, so a bad file is re-surveyed rather than fatal.
 */
public final class SurveyCodec {
    public static final int SCHEMA = 3;
    /** Schema 2: run-length arrays with the Surface part. Still read; written for tests. */
    public static final int SCHEMA_SURFACE = 2;
    /** The schema before the Surface part; still read; written for tests. */
    public static final int SCHEMA_NO_SURFACE = 1;

    private SurveyCodec() {}

    public static byte[] encode(List<SurveyRecord> records) {
        return encode(records, SCHEMA);
    }

    /** In a given schema: {@link #SCHEMA}, or an old one (for tests and goldens). */
    public static byte[] encode(List<SurveyRecord> records, int schema) {
        if (schema == SCHEMA) return encode3(records);
        if (schema != SCHEMA_SURFACE && schema != SCHEMA_NO_SURFACE) throw new IllegalArgumentException("schema " + schema);
        ByteWriter w = new ByteWriter();
        w.u8('H').u8('M').u8('N').u8('1');
        w.u16(schema);
        w.varint(records.size());
        for (SurveyRecord packed : records) {
            SurveyRecord r = packed.unpacked();
            w.i32(r.cx).i32(r.cz).u8(r.size).i16(r.minSection).i16(r.maxSection);
            w.u8(r.source.ordinal());
            w.varint(r.analyzer);
            w.varint(r.unknownNeighbours & 0xffL);
            keys(w, r.blockKeys);
            keys(w, r.fluidKeys);
            keys(w, r.envKeys);
            for (int lz = 0; lz < r.size; lz++)
                for (int lx = 0; lx < r.size; lx++) w.svarint(r.heights.top(lx, lz));
            for (int lz = 0; lz < r.size; lz++)
                for (int lx = 0; lx < r.size; lx++) w.svarint(r.heights.ground(lx, lz));
            for (int h : r.hashes) w.i32(h);
            for (FieldStore.Section s : r.field) {
                runs(w, s.value);
                runs(w, s.flags);
            }
            w.varint(r.shells.size());
            for (SurveyRecord.Shell sh : r.shells) {
                w.i16(sh.sy);
                runs(w, sh.block);
                runs(w, sh.fluid);
                runs(w, sh.env);
            }
            if (schema >= 2) surface(w, r.surface);
        }
        return w.toBytes();
    }

    private static byte[] encode3(List<SurveyRecord> records) {
        ByteWriter w = new ByteWriter();
        w.u8('H').u8('M').u8('N').u8('1');
        w.u16(SCHEMA);
        w.varint(records.size());
        for (SurveyRecord r : records) {
            w.i32(r.cx).i32(r.cz);
            w.u8(state(r));
            w.u8(r.unknownNeighbours & 0xff);
            w.varint(r.analyzer);
        }
        for (SurveyRecord r : records) {
            byte[] body = r.isPacked() ? r.body() : new Packing(r).all();
            w.u8(r.size).i16(r.minSection).i16(r.maxSection);
            long prev = 0;
            for (int lz = 0; lz < r.size; lz++)
                for (int lx = 0; lx < r.size; lx++) {
                    long v = r.heights.top(lx, lz);
                    w.svarint(v - prev);
                    prev = v;
                }
            prev = 0;
            for (int lz = 0; lz < r.size; lz++)
                for (int lx = 0; lx < r.size; lx++) {
                    long v = r.heights.ground(lx, lz);
                    w.svarint(v - prev);
                    prev = v;
                }
            for (int h : r.hashes) w.i32(h);
            surface(w, r.surface);
            w.varint(body.length);
            w.bytes(body, body.length);
        }
        return w.toBytes();
    }

    private static int state(SurveyRecord r) {
        return r.source.ordinal() | (r.surface != null ? 4 : 0);
    }

    /** The schema of a region file's bytes, or -1 when they aren't one. */
    public static int schema(byte[] data) {
        if (data == null || data.length < 6 || data[0] != 'H' || data[1] != 'M' || data[2] != 'N' || data[3] != '1') return -1;
        return (data[4] & 0xff) | ((data[5] & 0xff) << 8);
    }

    /** One record as a schema-3 file's index lists it: what the survey needs to know without loading the region. */
    public static final class Entry {
        public final int cx, cz, analyzer, unknownNeighbours;
        public final SurveyRecord.Source source;
        public final boolean surface;

        public Entry(int cx, int cz, SurveyRecord.Source source, boolean surface, int analyzer, int unknownNeighbours) {
            this.cx = cx;
            this.cz = cz;
            this.source = source;
            this.surface = surface;
            this.analyzer = analyzer;
            this.unknownNeighbours = unknownNeighbours;
        }

        public static Entry of(SurveyRecord r) {
            return new Entry(r.cx, r.cz, r.source, r.surface != null, r.analyzer, r.unknownNeighbours);
        }
    }

    /**
     * A schema-3 file's index, from its first bytes (a few kilobytes cover a full region); null when the bytes
     * aren't schema 3 or don't hold the whole index.
     */
    public static List<Entry> index(byte[] head) {
        if (schema(head) != SCHEMA) return null;
        try {
            ByteReader r = new ByteReader(head);
            r.i32();
            r.u16();
            int n = r.ivarint();
            List<Entry> out = new ArrayList<>();
            for (int k = 0; k < n; k++) {
                int cx = r.i32(), cz = r.i32(), st = r.u8(), un = r.u8(), an = r.ivarint();
                if ((st & 3) >= SurveyRecord.Source.values().length) return null;
                out.add(new Entry(cx, cz, SurveyRecord.Source.values()[st & 3], (st & 4) != 0, an, un));
            }
            return out;
        } catch (ByteReader.Truncated | IllegalArgumentException e) {
            return null;
        }
    }

    /** The records (packed), or null when the bytes aren't a valid file of a known schema. */
    public static List<SurveyRecord> decode(byte[] data) {
        int schema = schema(data);
        if (schema == SCHEMA) return decode3(data);
        if (schema != SCHEMA_SURFACE && schema != SCHEMA_NO_SURFACE) return null;
        try {
            ByteReader r = new ByteReader(data);
            r.i32();
            r.u16();
            int n = r.ivarint();
            List<SurveyRecord> out = new ArrayList<>();
            for (int k = 0; k < n; k++) {
                int cx = r.i32(), cz = r.i32(), size = r.u8(), minS = r.i16(), maxS = r.i16();
                int src = r.u8();
                if (src >= SurveyRecord.Source.values().length || size <= 0 || maxS < minS) return null;
                SurveyRecord rec = new SurveyRecord(cx, cz, size, minS, maxS, SurveyRecord.Source.values()[src]);
                rec.analyzer = r.ivarint();
                rec.unknownNeighbours = r.ivarint();
                readKeys(r, rec.blockKeys);
                readKeys(r, rec.fluidKeys);
                readKeys(r, rec.envKeys);
                for (int lz = 0; lz < size; lz++)
                    for (int lx = 0; lx < size; lx++) rec.heights.setTop(lx, lz, r.isvarint());
                for (int lz = 0; lz < size; lz++)
                    for (int lx = 0; lx < size; lx++) rec.heights.setGround(lx, lz, r.isvarint());
                for (int i = 0; i < rec.hashes.length; i++) rec.hashes[i] = r.i32();
                for (int sy = minS; sy <= maxS; sy++) {
                    FieldStore.Section s = new FieldStore.Section(cx, sy, cz, size);
                    readRuns(r, s.value);
                    readRuns(r, s.flags);
                    rec.field.add(s);
                }
                int shells = r.ivarint();
                for (int i = 0; i < shells; i++) {
                    int sy = r.i16();
                    if (sy < minS || sy > maxS) return null;
                    SurveyRecord.Shell sh = new SurveyRecord.Shell(sy, size * size * size);
                    readRuns(r, sh.block);
                    readRuns(r, sh.fluid);
                    readRuns(r, sh.env);
                    rec.shells.add(sh);
                }
                if (schema >= 2) rec.surface = readSurface(r, size);
                // Packed as it's read: an old region's records never need their arrays all at once.
                out.add(rec.pack());
            }
            return out;
        } catch (ByteReader.Truncated | IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            return null;
        }
    }

    private static List<SurveyRecord> decode3(byte[] data) {
        try {
            ByteReader r = new ByteReader(data);
            r.i32();
            r.u16();
            int n = r.ivarint();
            List<Entry> idx = new ArrayList<>();
            for (int k = 0; k < n; k++) {
                int cx = r.i32(), cz = r.i32(), st = r.u8(), un = r.u8(), an = r.ivarint();
                if ((st & 3) >= SurveyRecord.Source.values().length) return null;
                idx.add(new Entry(cx, cz, SurveyRecord.Source.values()[st & 3], (st & 4) != 0, an, un));
            }
            List<SurveyRecord> out = new ArrayList<>();
            for (Entry e : idx) {
                int size = r.u8(), minS = r.i16(), maxS = r.i16();
                if (size <= 0 || maxS < minS) return null;
                SurveyRecord rec = new SurveyRecord(e.cx, e.cz, size, minS, maxS, e.source);
                rec.analyzer = e.analyzer;
                rec.unknownNeighbours = e.unknownNeighbours;
                long prev = 0;
                for (int lz = 0; lz < size; lz++)
                    for (int lx = 0; lx < size; lx++) {
                        prev += r.svarint();
                        rec.heights.setTop(lx, lz, (int) prev);
                    }
                prev = 0;
                for (int lz = 0; lz < size; lz++)
                    for (int lx = 0; lx < size; lx++) {
                        prev += r.svarint();
                        rec.heights.setGround(lx, lz, (int) prev);
                    }
                for (int i = 0; i < rec.hashes.length; i++) rec.hashes[i] = r.i32();
                rec.surface = readSurface(r, size);
                if ((rec.surface != null) != e.surface) return null;
                rec.setBody(r.bytes(r.ivarint()));
                out.add(rec);
            }
            return out;
        } catch (ByteReader.Truncated | IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            return null;
        }
    }

    /** True when a packed body unpacks cleanly (decode checks the light parts only; this checks the voxels). */
    public static boolean bodyValid(SurveyRecord r) {
        try {
            r.unpacked();
            return true;
        } catch (ByteReader.Truncated | IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // The body: packing and unpacking, a section per step
    // ---------------------------------------------------------------------------------------------------

    private static final int OPEN = FieldStore.OPEN, VOLUME = FieldStore.VOLUME, OPEN_VOLUME = OPEN | VOLUME;

    /** Packs a record's field, keys and shell into its body, a section per {@link #step()}. */
    public static final class Packing {
        private final SurveyRecord r;
        private final ByteWriter w = new ByteWriter();
        private final int sky;
        private final int vol;
        private int i;
        private int shellIdx;

        public Packing(SurveyRecord r) {
            this.r = r;
            this.vol = r.size * r.size * r.size;
            keys(w, r.blockKeys);
            keys(w, r.fluidKeys);
            keys(w, r.envKeys);
            // The sky value: from the top down, where the sky is.
            int s = 0;
            for (int k = r.field.size() - 1; k >= 0; k--) {
                FieldStore.Section f = r.field.get(k);
                for (int q = 0; q < vol && s == 0; q++) {
                    if ((f.flags[q] & OPEN_VOLUME) == OPEN) s = f.value[q] & 0xff;
                }
                if (s != 0) break;
            }
            sky = s;
            w.u8(sky);
        }

        public SurveyRecord record() {
            return r;
        }

        /** Packs the next section; true when the record is packed (its body set, its arrays dropped). */
        public boolean step() {
            if (r.isPacked()) return true;
            int n = r.maxSection - r.minSection + 1;
            if (i < n) {
                FieldStore.Section f = r.field.get(i);
                SurveyRecord.Shell sh = null;
                while (shellIdx < r.shells.size() && r.shells.get(shellIdx).sy < r.minSection + i) shellIdx++;
                if (shellIdx < r.shells.size() && r.shells.get(shellIdx).sy == r.minSection + i) sh = r.shells.get(shellIdx);
                section(w, f, sh, r.size, sky);
                i++;
            }
            if (i < n) return false;
            r.setBody(w.toBytes());
            return true;
        }

        /** The body bytes, for a record that's being encoded but kept unpacked. */
        byte[] all() {
            int n = r.maxSection - r.minSection + 1;
            while (i < n) {
                FieldStore.Section f = r.field.get(i);
                SurveyRecord.Shell sh = r.shell(r.minSection + i);
                section(w, f, sh, r.size, sky);
                i++;
            }
            return w.toBytes();
        }
    }

    /** Unpacks a packed record into a fresh copy, a section per {@link #step()}. */
    public static final class Unpacking {
        private final SurveyRecord out;
        private final ByteReader rd;
        private final int sky;
        private int i;

        public Unpacking(SurveyRecord packed) {
            out = packed.lightCopy();
            rd = new ByteReader(packed.body());
            readKeys(rd, out.blockKeys);
            readKeys(rd, out.fluidKeys);
            readKeys(rd, out.envKeys);
            sky = rd.u8();
        }

        public SurveyRecord record() {
            return out;
        }

        /** Unpacks the next section; true when every section is in. */
        public boolean step() {
            int n = out.maxSection - out.minSection + 1;
            if (i < n) {
                int sy = out.minSection + i;
                FieldStore.Section f = new FieldStore.Section(out.cx, sy, out.cz, out.size);
                SurveyRecord.Shell sh = readSection(rd, f, out.size, sky, out);
                out.field.add(f);
                if (sh != null) out.shells.add(sh);
                i++;
            }
            return i >= n;
        }
    }

    /** One section of the body. */
    private static void section(ByteWriter w, FieldStore.Section f, SurveyRecord.Shell sh, int size, int sky) {
        int vol = size * size * size;
        byte[] fl = f.flags, val = f.value;
        // Flags: runs.
        int i = 0;
        while (i < vol) {
            int j = i + 1;
            while (j < vol && fl[j] == fl[i]) j++;
            w.varint(j - i);
            w.u8(fl[i] & 0xff);
            i = j;
        }
        // Values: bits for the open cells in the volume; exceptions elsewhere.
        Bits bits = new Bits();
        int exc = 0;
        for (int q = 0; q < vol; q++) {
            int f0 = fl[q];
            int v = val[q] & 0xff;
            if ((f0 & OPEN_VOLUME) == OPEN_VOLUME) {
                int d = predict(fl, val, q, size, sky) - v;
                switch (d) {
                    case 0: bits.put(0, 1); break;
                    case 2: bits.put(2, 2); break;
                    case 1: bits.put(12, 4); break;
                    case 3: bits.put(13, 4); break;
                    case 4: bits.put(14, 4); break;
                    default:
                        bits.put(15, 4);
                        bits.put(v, 8);
                }
            } else if (v != implied(f0, sky)) {
                exc++;
            }
        }
        byte[] b = bits.toBytes();
        w.varint(b.length);
        w.bytes(b, b.length);
        w.varint(exc);
        int last = 0;
        for (int q = 0; q < vol && exc > 0; q++) {
            int f0 = fl[q];
            if ((f0 & OPEN_VOLUME) == OPEN_VOLUME) continue;
            int v = val[q] & 0xff;
            if (v == implied(f0, sky)) continue;
            w.varint(q - last);
            w.u8(v);
            last = q;
        }
        // Shell.
        if (sh == null) {
            w.u8(0);
            return;
        }
        w.u8(1);
        int diffs = 0;
        for (int q = 0; q < vol; q++) {
            if ((sh.block[q] != 0) != predictedShell(fl, q, size)) diffs++;
        }
        w.varint(diffs);
        last = 0;
        for (int q = 0; q < vol && diffs > 0; q++) {
            if ((sh.block[q] != 0) == predictedShell(fl, q, size)) continue;
            w.varint(q - last);
            last = q;
        }
        Runs open = new Runs(w), solid = new Runs(w);
        for (int q = 0; q < vol; q++) {
            if (sh.block[q] != 0 && (fl[q] & OPEN) != 0) open.add(sh.block[q] & 0xffff);
        }
        open.end();
        for (int q = 0; q < vol; q++) {
            if (sh.block[q] != 0 && (fl[q] & OPEN) == 0) solid.add(sh.block[q] & 0xffff);
        }
        solid.end();
        Runs fluid = new Runs(w);
        for (int q = 0; q < vol; q++) {
            if (sh.block[q] != 0) fluid.add(sh.fluid[q] & 0xffff);
        }
        fluid.end();
        Runs env = new Runs(w);
        for (int q = 0; q < vol; q++) {
            if (sh.block[q] != 0) env.add(sh.env[q] & 0xffff);
        }
        env.end();
    }

    /** Reads one section of the body into {@code f}; returns its shell, or null. */
    private static SurveyRecord.Shell readSection(ByteReader r, FieldStore.Section f, int size, int sky, SurveyRecord rec) {
        int vol = size * size * size;
        byte[] fl = f.flags, val = f.value;
        int i = 0;
        while (i < vol) {
            int run = r.ivarint();
            byte v = (byte) r.u8();
            if (run <= 0 || i + run > vol) throw new IllegalArgumentException("bad run");
            for (int k = 0; k < run; k++) fl[i++] = v;
        }
        BitReader bits = new BitReader(r.bytes(r.ivarint()));
        for (int q = 0; q < vol; q++) {
            int f0 = fl[q];
            if ((f0 & OPEN_VOLUME) == OPEN_VOLUME) {
                int p = predict(fl, val, q, size, sky);
                int v;
                if (bits.get(1) == 0) {
                    v = p;
                } else if (bits.get(1) == 0) {
                    v = p - 2;
                } else {
                    int c = bits.get(2);
                    v = c == 0 ? p - 1 : c == 1 ? p - 3 : c == 2 ? p - 4 : bits.get(8);
                }
                val[q] = (byte) v;
            } else {
                val[q] = (byte) implied(f0, sky);
            }
        }
        int exc = r.ivarint();
        int at = 0;
        for (int k = 0; k < exc; k++) {
            at += r.ivarint();
            if (at < 0 || at >= vol) throw new IllegalArgumentException("bad exception");
            val[at] = (byte) r.u8();
        }
        if (r.u8() == 0) return null;
        SurveyRecord.Shell sh = new SurveyRecord.Shell(f.sy, vol);
        boolean[] mask = new boolean[vol];
        for (int q = 0; q < vol; q++) mask[q] = predictedShell(fl, q, size);
        int diffs = r.ivarint();
        at = 0;
        for (int k = 0; k < diffs; k++) {
            at += r.ivarint();
            if (at < 0 || at >= vol) throw new IllegalArgumentException("bad shell difference");
            mask[at] = !mask[at];
        }
        int nb = rec.blockKeys.size(), nf = rec.fluidKeys.size(), ne = rec.envKeys.size();
        RunReader open = new RunReader(r);
        for (int q = 0; q < vol; q++) {
            if (mask[q] && (fl[q] & OPEN) != 0) sh.block[q] = (short) open.next(1, nb);
        }
        open.end();
        RunReader solid = new RunReader(r);
        for (int q = 0; q < vol; q++) {
            if (mask[q] && (fl[q] & OPEN) == 0) sh.block[q] = (short) solid.next(1, nb);
        }
        solid.end();
        RunReader fluid = new RunReader(r);
        for (int q = 0; q < vol; q++) {
            if (mask[q]) sh.fluid[q] = (short) fluid.next(0, nf);
        }
        fluid.end();
        RunReader env = new RunReader(r);
        for (int q = 0; q < vol; q++) {
            if (mask[q]) sh.env[q] = (short) env.next(0, ne);
        }
        env.end();
        return sh;
    }

    private static int implied(int flags, int sky) {
        return (flags & OPEN) == 0 ? 0 : sky;
    }

    /** A cell's neighbour's value for the prediction: -1 when it doesn't count. */
    private static int nv(byte[] fl, byte[] val, int q) {
        int f = fl[q];
        if ((f & OPEN) == 0) return 0;
        if ((f & OPEN_VOLUME) == OPEN_VOLUME) return val[q] & 0xff;
        return -1;
    }

    private static int predict(byte[] fl, byte[] val, int q, int size, int sky) {
        int lx = q % size, lz = (q / size) % size, ly = q / (size * size);
        int best = Integer.MAX_VALUE;
        if (lx > 0) {
            int v = nv(fl, val, q - 1);
            if (v >= 0) best = Math.min(best, v + 3);
        }
        if (lz > 0) {
            int v = nv(fl, val, q - size);
            if (v >= 0) best = Math.min(best, v + 3);
        }
        if (ly > 0) {
            int v = nv(fl, val, q - size * size);
            if (v >= 0) best = Math.min(best, v + 3);
        }
        if (lx > 0 && lz > 0) {
            int v = nv(fl, val, q - size - 1);
            if (v >= 0) best = Math.min(best, v + 4);
        }
        if (best == Integer.MAX_VALUE) return 3;
        return sky > 0 ? Math.min(best, sky) : best;
    }

    private static boolean ov(byte[] fl, int q) {
        return (fl[q] & OPEN_VOLUME) == OPEN_VOLUME;
    }

    /** The shell as the flags predict it: an open cell in the volume, or a cell not open beside one. */
    private static boolean predictedShell(byte[] fl, int q, int size) {
        if (ov(fl, q)) return true;
        if ((fl[q] & OPEN) != 0) return false;
        int lx = q % size, lz = (q / size) % size, ly = q / (size * size), layer = size * size;
        return (lx > 0 && ov(fl, q - 1)) || (lx < size - 1 && ov(fl, q + 1))
            || (lz > 0 && ov(fl, q - size)) || (lz < size - 1 && ov(fl, q + size))
            || (ly > 0 && ov(fl, q - layer)) || (ly < size - 1 && ov(fl, q + layer));
    }

    private static final class Bits {
        private final ByteWriter w = new ByteWriter();
        private int acc;
        private int n;

        void put(int v, int count) {
            for (int k = count - 1; k >= 0; k--) {
                acc = (acc << 1) | ((v >> k) & 1);
                if (++n == 8) {
                    w.u8(acc);
                    acc = 0;
                    n = 0;
                }
            }
        }

        byte[] toBytes() {
            if (n > 0) {
                w.u8(acc << (8 - n));
                acc = 0;
                n = 0;
            }
            return w.toBytes();
        }
    }

    private static final class BitReader {
        private final byte[] b;
        private int bit;

        BitReader(byte[] b) {
            this.b = b;
        }

        int get(int count) {
            int v = 0;
            for (int k = 0; k < count; k++) {
                int byteAt = bit >> 3;
                if (byteAt >= b.length) throw new IllegalArgumentException("bits run out");
                v = (v << 1) | ((b[byteAt] >> (7 - (bit & 7))) & 1);
                bit++;
            }
            return v;
        }
    }

    /** Runs of a stream of values: varint run, varint value. */
    private static final class Runs {
        private final ByteWriter w;
        private int value = -1;
        private int run;

        Runs(ByteWriter w) {
            this.w = w;
        }

        void add(int v) {
            if (v == value) {
                run++;
                return;
            }
            end();
            value = v;
            run = 1;
        }

        void end() {
            if (run > 0) {
                w.varint(run);
                w.varint(value);
            }
            run = 0;
            value = -1;
        }
    }

    private static final class RunReader {
        private final ByteReader r;
        private int value;
        private int left;

        RunReader(ByteReader r) {
            this.r = r;
        }

        int next(int min, int max) {
            if (left == 0) {
                left = r.ivarint();
                value = r.ivarint();
                if (left <= 0 || value < min || value > max) throw new IllegalArgumentException("bad run");
            }
            left--;
            return value;
        }

        void end() {
            if (left != 0) throw new IllegalArgumentException("run past its cells");
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Shared parts
    // ---------------------------------------------------------------------------------------------------

    private static void surface(ByteWriter w, SurveyRecord.Surface sf) {
        if (sf == null) {
            w.u8(0);
            return;
        }
        w.u8(1);
        keys(w, sf.keys);
        runs(w, sf.fluid);
        for (int c = 0; c < sf.zone.length; c++) {
            w.varint(sf.zone[c]);
            w.varint(sf.biome[c]);
        }
    }

    private static SurveyRecord.Surface readSurface(ByteReader r, int size) {
        int present = r.u8();
        if (present == 0) return null;
        if (present != 1) throw new IllegalArgumentException("bad surface");
        SurveyRecord.Surface sf = new SurveyRecord.Surface(size);
        readKeys(r, sf.keys);
        readRuns(r, sf.fluid);
        int n = sf.keys.size();
        for (int c = 0; c < sf.zone.length; c++) {
            sf.zone[c] = r.ivarint();
            sf.biome[c] = r.ivarint();
            if (sf.zone[c] < 0 || sf.zone[c] > n || sf.biome[c] < 0 || sf.biome[c] > n) throw new IllegalArgumentException("bad key");
        }
        for (short f : sf.fluid) {
            if (f < 0 || f > n) throw new IllegalArgumentException("bad key");
        }
        return sf;
    }

    private static void keys(ByteWriter w, List<String> keys) {
        w.varint(keys.size());
        for (String k : keys) w.string(k);
    }

    private static void readKeys(ByteReader r, List<String> keys) {
        int n = r.ivarint();
        for (int i = 0; i < n; i++) keys.add(r.string());
    }

    private static void runs(ByteWriter w, byte[] a) {
        int i = 0;
        while (i < a.length) {
            int j = i + 1;
            while (j < a.length && a[j] == a[i]) j++;
            w.varint(j - i);
            w.u8(a[i] & 0xff);
            i = j;
        }
    }

    private static void readRuns(ByteReader r, byte[] a) {
        int i = 0;
        while (i < a.length) {
            int run = r.ivarint();
            byte v = (byte) r.u8();
            if (run <= 0 || i + run > a.length) throw new IllegalArgumentException("bad run");
            for (int k = 0; k < run; k++) a[i++] = v;
        }
    }

    private static void runs(ByteWriter w, short[] a) {
        int i = 0;
        while (i < a.length) {
            int j = i + 1;
            while (j < a.length && a[j] == a[i]) j++;
            w.varint(j - i);
            w.varint(a[i] & 0xffff);
            i = j;
        }
    }

    private static void readRuns(ByteReader r, short[] a) {
        int i = 0;
        while (i < a.length) {
            int run = r.ivarint();
            short v = (short) r.ivarint();
            if (run <= 0 || i + run > a.length) throw new IllegalArgumentException("bad run");
            for (int k = 0; k < run; k++) a[i++] = v;
        }
    }
}
