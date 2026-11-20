package halsmapper.core.find;

import halsmapper.core.geom.Pos;
import halsmapper.core.inventory.SectionSummary;
import halsmapper.core.lang.Lang;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/**
 * FluidFinder (design V1.0 §3): pools are connected surface cells (fluid with open air above), 26-connected,
 * with their area. Surface positions are capped per section, so a big lake's area is a lower bound
 * ({@link FinderRow#atLeast}).
 */
public final class FluidFinder implements Finder {
    private final FinderQuery q;
    private final Lang lang;
    private final int size;
    private final TreeMap<Long, List<SectionSummary.FluidSpot>> bySection = new TreeMap<>();
    private final TreeMap<Long, Boolean> overflow = new TreeMap<>();

    public FluidFinder(FinderQuery q, Lang lang, int sectionSize) {
        this.q = q;
        this.lang = lang;
        this.size = sectionSize;
    }

    @Override
    public void section(SectionSummary s, int bandRank) {
        List<SectionSummary.FluidSpot> keep = new ArrayList<>();
        for (SectionSummary.FluidSpot f : s.fluidSurface) {
            if (Match.key(q.what, f.key, null)) keep.add(f);
        }
        bySection.put(s.key(), keep);
        overflow.put(s.key(), s.fluidSurfaceOverflow > 0 && !keep.isEmpty());
    }

    @Override
    public List<FinderRow> rows() {
        List<Pos> cells = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (List<SectionSummary.FluidSpot> l : bySection.values()) {
            for (SectionSummary.FluidSpot f : l) {
                cells.add(f.pos);
                keys.add(f.key);
            }
        }
        boolean capped = overflow.containsValue(Boolean.TRUE);
        List<FinderRow> rows = new ArrayList<>();
        for (Clusters.Group g : Clusters.of(cells, keys)) {
            String label = lang.get("find.fluid.pool", "fluid", Names.fluid(lang, g.key), "n", g.cells.size());
            rows.add(FinderRow.of(q, size, lang, g.key, label, g.nearest(q.centre), g.cells.size(), capped));
        }
        Collections.sort(rows);
        return rows;
    }
}
