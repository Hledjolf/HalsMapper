package halsmapper.core.find;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Pos;
import halsmapper.core.inventory.SectionSummary;
import halsmapper.core.lang.Lang;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * StoneFinder, the general block finder (design V1.0 §3): any block key, class or word. A histogram pass
 * over the summaries picks the sections that hold a match; a positional pass reads only those, one section
 * per grain, and lists the matching cells (exposed ones by default). Matching cells cluster 26-connected per
 * key into rows.
 */
public final class StoneFinder implements Finder {
    /** Positions kept per section; more only counted. */
    public static final int MAX_PER_SECTION = 1024;

    private final FinderQuery q;
    private final ChunkSource src;
    private final BlockTable bt;
    private final Lang lang;
    private final int size;
    private final boolean[] matchById;
    private final List<long[]> queue = new ArrayList<>(); // {cx, sy, cz}
    private final Set<Long> queued = new HashSet<>();
    private final TreeMap<Long, List<Pos>> cells = new TreeMap<>();
    private final TreeMap<Long, List<String>> cellKeys = new TreeMap<>();
    private boolean capped;
    private WorldView view;

    public StoneFinder(FinderQuery q, ChunkSource src, Lang lang) {
        this.q = q;
        this.src = src;
        this.bt = src.blocks();
        this.lang = lang;
        this.size = src.sectionSize();
        this.matchById = new boolean[bt.size()];
        for (int id = 0; id < bt.size(); id++) {
            BlockInfo b = bt.get(id);
            matchById[id] = b.id == id && !b.isAir() && Match.key(q.what, b.key, b.cls);
        }
        this.view = new WorldView(src);
    }

    private boolean matches(String key) {
        BlockInfo b = bt.byKey(key);
        return b != null && b.id >= 0 && b.id < matchById.length && matchById[b.id];
    }

    @Override
    public void section(SectionSummary s, int bandRank) {
        if (queued.contains(s.key())) return;
        Map<String, Integer> hist = q.exposedOnly ? s.exposed : s.blocks;
        boolean any = false;
        for (String k : hist.keySet()) {
            if (matches(k)) {
                any = true;
                break;
            }
        }
        // Exposure may still be pending on a face: the positional pass checks exposure itself.
        if (!any && q.exposedOnly && s.pendingFaces != 0) {
            for (String k : s.blocks.keySet()) {
                if (matches(k)) {
                    any = true;
                    break;
                }
            }
        }
        if (!any) return;
        queued.add(s.key());
        queue.add(new long[] {s.cx, s.sy, s.cz});
    }

    @Override
    public boolean hasWork() {
        return !queue.isEmpty();
    }

    @Override
    public void work() {
        long[] next = queue.remove(0);
        int cx = (int) next[0], sy = (int) next[1], cz = (int) next[2];
        if (view.sectionsRead() > 64) view = new WorldView(src);
        SectionData s = view.section(cx, sy, cz);
        long k = SectionSummary.sectionKey(cx, sy, cz);
        List<Pos> found = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        if (s != null) {
            int ox = s.originX(), oy = s.originY(), oz = s.originZ();
            for (int ly = 0; ly < size; ly++)
                for (int lz = 0; lz < size; lz++)
                    for (int lx = 0; lx < size; lx++) {
                        int id = s.blocks[s.index(lx, ly, lz)];
                        if (id < 0 || id >= matchById.length || !matchById[id]) continue;
                        int x = ox + lx, y = oy + ly, z = oz + lz;
                        if (q.exposedOnly && !exposed(x, y, z)) continue;
                        if (found.size() >= MAX_PER_SECTION) {
                            capped = true;
                            continue;
                        }
                        found.add(new Pos(x, y, z));
                        keys.add(bt.get(id).key);
                    }
        }
        cells.put(k, found);
        cellKeys.put(k, keys);
    }

    private boolean exposed(int x, int y, int z) {
        return open(x - 1, y, z) || open(x + 1, y, z) || open(x, y - 1, z) || open(x, y + 1, z) || open(x, y, z - 1) || open(x, y, z + 1);
    }

    private boolean open(int x, int y, int z) {
        return view.isOpen(x, y, z) || view.fluid(x, y, z) != 0;
    }

    @Override
    public List<FinderRow> rows() {
        List<Pos> all = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (Map.Entry<Long, List<Pos>> e : cells.entrySet()) {
            all.addAll(e.getValue());
            keys.addAll(cellKeys.get(e.getKey()));
        }
        List<FinderRow> rows = new ArrayList<>();
        for (Clusters.Group g : Clusters.of(all, keys)) {
            String label = lang.get("find.stone", "block", Names.block(bt, g.key), "n", g.cells.size());
            rows.add(FinderRow.of(q, size, lang, g.key, label, g.nearest(q.centre), g.cells.size(), capped));
        }
        Collections.sort(rows);
        return rows;
    }
}
