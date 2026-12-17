package halsmapper.core.find;

import halsmapper.core.inventory.ChunkRecord;
import halsmapper.core.inventory.Inventory;
import halsmapper.core.inventory.SectionSummary;
import halsmapper.core.inventory.SpawnerRecord;
import halsmapper.core.lang.Lang;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/**
 * SpawnerFinder (design V1.0 §3) over the chunk records' spawners: {@code what} is {@code any}, a kind
 * ({@code marker}, {@code block}, {@code prefab}), or a word of the spawner's id or what it spawns. Within
 * the query's radius and bands.
 */
public final class SpawnerFinder implements Finder {
    private final FinderQuery q;
    private final Lang lang;
    private final int size;
    private final TreeMap<Long, List<SpawnerRecord>> byChunk = new TreeMap<>();

    public SpawnerFinder(FinderQuery q, Lang lang, int sectionSize) {
        this.q = q;
        this.lang = lang;
        this.size = sectionSize;
    }

    @Override
    public void section(SectionSummary s, int bandRank) {}

    @Override
    public void chunk(ChunkRecord record) {
        List<SpawnerRecord> keep = new ArrayList<>();
        int b0 = Math.floorDiv(q.centre.y, size);
        for (SpawnerRecord sp : record.spawners) {
            int band = Math.floorDiv(sp.pos.y, size) - b0;
            if (q.bandsUp >= 0 && band > q.bandsUp) continue;
            if (q.bandsDown >= 0 && -band > q.bandsDown) continue;
            if (matches(sp)) keep.add(sp);
        }
        byChunk.put(Inventory.chunkKey(record.cx, record.cz), keep);
    }

    private boolean matches(SpawnerRecord sp) {
        if (Match.any(q.what) || q.what.equals(sp.kind.id) || q.what.equals(sp.id)) return true;
        return Match.word(q.what, sp.id) || (sp.npc != null && (q.what.equals(sp.npc) || Match.word(q.what, sp.npc)));
    }

    @Override
    public List<FinderRow> rows() {
        List<FinderRow> rows = new ArrayList<>();
        for (List<SpawnerRecord> l : byChunk.values()) {
            for (SpawnerRecord sp : l) {
                String what = sp.npc != null ? sp.npc : Names.readable(sp.id);
                String label = lang.get("find.spawner." + sp.kind.id, "what", what);
                if (sp.suppressed) label = lang.get("find.spawner.suppressed", "label", label);
                rows.add(FinderRow.of(q, size, lang, sp.id, label, sp.pos, 1, false));
            }
        }
        Collections.sort(rows);
        return rows;
    }
}
