package halsmapper.core.inventory;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.prefab.PrefabHit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The {@code .hmi} region file (design V1.0 §2.5), core code only so tests and fixtures use the same codec.
 *
 * <pre>
 * magic "HMI1", u16 schema, u16 keyCount, [keyCount strings], u32 chunkCount,
 * per chunk: i32 cx, i32 cz, u16 sectionCount,
 *            per section: i16 sy, u32 payload length, payload (varints; see writeSection),
 *            u16 spawnerCount, [spawner records], u16 prefabHitCount, [prefab hit records]
 * </pre>
 * Little-endian. Every string (block, fluid and environment keys, builds, spawner and prefab names) goes
 * into one sorted key table and is written as its index. The section payload is length-prefixed so a reader
 * can skip one it doesn't understand. Positions inside a section are local (0..size-1); spawners and prefab
 * hits use world coordinates.
 */
public final class HmiCodec {
    private HmiCodec() {}

    /** 2: content hashes over block keys, not runtime ids (ids change between boots, HM-010). */
    public static final int SCHEMA = 2;
    private static final int[] MAGIC = {'H', 'M', 'I', '1'};

    /** A decode's outcome: records, or an error (result values, not exceptions). */
    public static final class Result {
        public final List<ChunkRecord> records;
        public final String error;

        Result(List<ChunkRecord> records, String error) {
            this.records = records;
            this.error = error;
        }

        public boolean ok() {
            return error == null;
        }
    }

    public static byte[] encode(List<ChunkRecord> records) {
        TreeSet<String> keySet = new TreeSet<>();
        for (ChunkRecord r : records) collectKeys(r, keySet);
        Map<String, Integer> index = new HashMap<>();
        ByteWriter w = new ByteWriter();
        for (int m : MAGIC) w.u8(m);
        w.u16(SCHEMA);
        w.u16(keySet.size());
        for (String k : keySet) {
            index.put(k, index.size());
            w.string(k);
        }
        w.i32(records.size());
        for (ChunkRecord r : records) {
            w.i32(r.cx).i32(r.cz).u16(r.sections.size());
            for (SectionSummary s : r.sections.values()) {
                w.i16(s.sy);
                ByteWriter p = new ByteWriter();
                writeSection(p, s, index);
                w.block(p);
            }
            w.u16(r.spawners.size());
            for (SpawnerRecord sp : r.spawners) {
                w.u8(sp.kind.ordinal());
                w.varint(index.get(sp.id));
                w.svarint(sp.pos.x).svarint(sp.pos.y).svarint(sp.pos.z);
                w.varint(sp.npc == null ? 0 : index.get(sp.npc) + 1);
                w.svarint(sp.respawnSeconds);
            }
            w.u16(r.prefabHits.size());
            for (PrefabHit h : r.prefabHits) {
                w.varint(index.get(h.prefab)).varint(index.get(h.family));
                w.svarint(h.anchor.x).svarint(h.anchor.y).svarint(h.anchor.z);
                w.varint(h.rotation).u8(h.mirrored ? 1 : 0).varint(h.match);
                w.svarint(h.bounds.minX).svarint(h.bounds.minY).svarint(h.bounds.minZ);
                w.svarint(h.bounds.maxX).svarint(h.bounds.maxY).svarint(h.bounds.maxZ);
                w.varint(h.tier);
                w.varint(h.blocks);
            }
        }
        return w.toBytes();
    }

    private static void collectKeys(ChunkRecord r, TreeSet<String> keys) {
        for (SectionSummary s : r.sections.values()) {
            keys.addAll(s.blocks.keySet());
            keys.addAll(s.exposed.keySet());
            keys.addAll(s.fluids.keySet());
            keys.addAll(s.env.keySet());
            for (SectionSummary.OreSpot o : s.ores) keys.add(o.key);
            for (SectionSummary.FluidSpot f : s.fluidSurface) keys.add(f.key);
            keys.add(s.build == null ? "" : s.build);
        }
        for (SpawnerRecord sp : r.spawners) {
            keys.add(sp.id);
            if (sp.npc != null) keys.add(sp.npc);
        }
        for (PrefabHit h : r.prefabHits) {
            keys.add(h.prefab);
            keys.add(h.family);
        }
    }

    private static void writeHist(ByteWriter p, TreeMap<String, Integer> h, Map<String, Integer> index) {
        p.varint(h.size());
        for (Map.Entry<String, Integer> e : h.entrySet()) p.varint(index.get(e.getKey())).varint(e.getValue());
    }

    private static void writeColumns(ByteWriter p, short[] col) {
        if (col == null) {
            p.u8(0);
            return;
        }
        p.u8(1);
        for (short v : col) p.varint(v + 1);
    }

    private static void writeSection(ByteWriter p, SectionSummary s, Map<String, Integer> index) {
        p.varint(s.size);
        p.i32(s.hashHi).i32(s.hashLo);
        p.varint(s.tick < 0 ? 0 : s.tick);
        p.varint(index.get(s.build == null ? "" : s.build));
        writeHist(p, s.blocks, index);
        writeHist(p, s.exposed, index);
        p.varint(s.ores.size()).varint(s.oreOverflow);
        int ox = s.cx * s.size, oy = s.sy * s.size, oz = s.cz * s.size;
        for (SectionSummary.OreSpot o : s.ores) {
            p.varint(o.pos.x - ox).varint(o.pos.y - oy).varint(o.pos.z - oz).varint(index.get(o.key)).u8(o.exposed ? 1 : 0);
        }
        writeHist(p, s.fluids, index);
        p.varint(s.fluidSurface.size()).varint(s.fluidSurfaceOverflow);
        for (SectionSummary.FluidSpot f : s.fluidSurface) {
            p.varint(f.pos.x - ox).varint(f.pos.y - oy).varint(f.pos.z - oz).varint(index.get(f.key));
        }
        writeHist(p, s.env, index);
        p.varint(s.air).varint(s.built).varint(s.pendingFaces);
        writeColumns(p, s.columnTop);
        writeColumns(p, s.columnGround);
    }

    public static Result decode(byte[] data) {
        try {
            ByteReader r = new ByteReader(data);
            for (int m : MAGIC) {
                if (r.u8() != m) return new Result(new ArrayList<>(), "not an HMI file");
            }
            int schema = r.u16();
            if (schema != SCHEMA) return new Result(new ArrayList<>(), "schema " + schema + " not supported");
            int nKeys = r.u16();
            String[] keys = new String[nKeys];
            for (int i = 0; i < nKeys; i++) keys[i] = r.string();
            int nChunks = r.i32();
            if (nChunks < 0) return new Result(new ArrayList<>(), "bad chunk count");
            List<ChunkRecord> out = new ArrayList<>();
            for (int c = 0; c < nChunks; c++) {
                int cx = r.i32(), cz = r.i32();
                int nSec = r.u16();
                List<SectionSummary> secs = new ArrayList<>();
                for (int k = 0; k < nSec; k++) {
                    int sy = r.i16();
                    secs.add(readSection(r.block(), cx, sy, cz, keys));
                }
                int size = secs.isEmpty() ? 32 : secs.get(0).size;
                int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
                for (SectionSummary s : secs) {
                    min = Math.min(min, s.sy);
                    max = Math.max(max, s.sy);
                }
                ChunkRecord rec = new ChunkRecord(cx, cz, size, secs.isEmpty() ? 0 : min, secs.isEmpty() ? 0 : max);
                for (SectionSummary s : secs) rec.sections.put(s.sy, s);
                int nSp = r.u16();
                for (int k = 0; k < nSp; k++) {
                    int kind = r.u8();
                    if (kind >= SpawnerRecord.Kind.values().length) throw new ByteReader.Truncated("bad spawner kind");
                    String id = key(keys, r.ivarint());
                    Pos pos = new Pos(r.isvarint(), r.isvarint(), r.isvarint());
                    int npc = r.ivarint();
                    int respawn = r.isvarint();
                    rec.spawners.add(new SpawnerRecord(SpawnerRecord.Kind.values()[kind], id, pos, npc == 0 ? null : key(keys, npc - 1), respawn));
                }
                int nHits = r.u16();
                for (int k = 0; k < nHits; k++) {
                    String prefab = key(keys, r.ivarint()), family = key(keys, r.ivarint());
                    Pos anchor = new Pos(r.isvarint(), r.isvarint(), r.isvarint());
                    int rot = r.ivarint();
                    boolean mirrored = r.u8() != 0;
                    int match = r.ivarint();
                    Box b = new Box(r.isvarint(), r.isvarint(), r.isvarint(), r.isvarint(), r.isvarint(), r.isvarint());
                    int tier = r.ivarint();
                    int blocks = r.ivarint();
                    rec.prefabHits.add(new PrefabHit(prefab, family, anchor, rot, mirrored, match, b, tier, blocks));
                }
                out.add(rec);
            }
            return new Result(out, null);
        } catch (ByteReader.Truncated e) {
            return new Result(new ArrayList<>(), e.getMessage());
        }
    }

    private static String key(String[] keys, int i) {
        if (i < 0 || i >= keys.length) throw new ByteReader.Truncated("key index out of range");
        return keys[i];
    }

    private static void readHist(ByteReader p, TreeMap<String, Integer> h, String[] keys) {
        int n = p.ivarint();
        for (int i = 0; i < n; i++) h.put(key(keys, p.ivarint()), p.ivarint());
    }

    private static short[] readColumns(ByteReader p, int size) {
        if (p.u8() == 0) return null;
        short[] col = new short[size * size];
        for (int i = 0; i < col.length; i++) col[i] = (short) (p.ivarint() - 1);
        return col;
    }

    private static SectionSummary readSection(ByteReader p, int cx, int sy, int cz, String[] keys) {
        int size = p.ivarint();
        if (size <= 0 || size > 1024) throw new ByteReader.Truncated("bad section size");
        SectionSummary s = new SectionSummary(cx, sy, cz, size);
        s.hashHi = p.i32();
        s.hashLo = p.i32();
        s.tick = p.varint();
        String build = key(keys, p.ivarint());
        s.build = build.isEmpty() ? null : build;
        readHist(p, s.blocks, keys);
        readHist(p, s.exposed, keys);
        int nOres = p.ivarint();
        s.oreOverflow = p.ivarint();
        int ox = cx * size, oy = sy * size, oz = cz * size;
        for (int i = 0; i < nOres; i++) {
            Pos pos = new Pos(ox + p.ivarint(), oy + p.ivarint(), oz + p.ivarint());
            String k = key(keys, p.ivarint());
            s.ores.add(new SectionSummary.OreSpot(pos, k, p.u8() != 0));
        }
        readHist(p, s.fluids, keys);
        int nSurf = p.ivarint();
        s.fluidSurfaceOverflow = p.ivarint();
        for (int i = 0; i < nSurf; i++) {
            Pos pos = new Pos(ox + p.ivarint(), oy + p.ivarint(), oz + p.ivarint());
            s.fluidSurface.add(new SectionSummary.FluidSpot(pos, key(keys, p.ivarint())));
        }
        readHist(p, s.env, keys);
        s.air = p.ivarint();
        s.built = p.ivarint();
        s.pendingFaces = p.ivarint();
        s.columnTop = readColumns(p, size);
        s.columnGround = readColumns(p, size);
        return s;
    }
}
