package halsmapper.core.find;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Pos;
import halsmapper.core.inventory.SectionSummary;
import halsmapper.core.lang.Lang;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/**
 * OreFinder (design V1.0 §3): ore positions from the section summaries, exposed only by default; buried ores
 * only for operators. Nearby hits of the same ore (26-connected) merge into one vein row with its count.
 */
public final class OreFinder implements Finder {
    private final FinderQuery q;
    private final BlockTable bt;
    private final Lang lang;
    private final int size;
    private final boolean exposedOnly;
    private final TreeMap<Long, List<SectionSummary.OreSpot>> bySection = new TreeMap<>();
    private final TreeMap<Long, Boolean> overflow = new TreeMap<>();

    public OreFinder(FinderQuery q, BlockTable bt, Lang lang, int sectionSize) {
        this.q = q;
        this.bt = bt;
        this.lang = lang;
        this.size = sectionSize;
        this.exposedOnly = q.exposedOnly || !q.operator;
    }

    @Override
    public void section(SectionSummary s, int bandRank) {
        List<SectionSummary.OreSpot> keep = new ArrayList<>();
        for (SectionSummary.OreSpot o : s.ores) {
            if (exposedOnly && !o.exposed) continue;
            if (!Match.key(q.what, o.key, BlockClass.ORE)) continue;
            keep.add(o);
        }
        bySection.put(s.key(), keep);
        overflow.put(s.key(), s.oreOverflow > 0 || (exposedOnly && s.pendingFaces != 0));
    }

    @Override
    public List<FinderRow> rows() {
        List<Pos> cells = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (List<SectionSummary.OreSpot> l : bySection.values()) {
            for (SectionSummary.OreSpot o : l) {
                cells.add(o.pos);
                keys.add(o.key);
            }
        }
        boolean capped = overflow.containsValue(Boolean.TRUE);
        List<FinderRow> rows = new ArrayList<>();
        for (Clusters.Group g : Clusters.of(cells, keys)) {
            String name = Names.block(bt, g.key);
            String label = g.cells.size() > 1
                ? lang.get("find.ore.vein", "block", name, "n", g.cells.size())
                : lang.get("find.ore.one", "block", name);
            rows.add(FinderRow.of(q, size, lang, g.key, label, g.nearest(q.centre), g.cells.size(), capped));
        }
        Collections.sort(rows);
        return rows;
    }
}
