package halsmapper.core.find;

import halsmapper.core.inventory.ChunkRecord;
import halsmapper.core.inventory.SectionSummary;

import java.util.List;

/**
 * A finder over the scan's stream (design V1.0 §3). It's fed sections (possibly the same one again, updated)
 * and chunk records; it may have extra sliced work of its own (the StoneFinder's positional pass). Its rows
 * can be read at any time: results stream in as the scan proceeds.
 */
public interface Finder {
    void section(SectionSummary s, int bandRank);

    default void chunk(ChunkRecord record) {}

    /** More grains of its own work waiting. */
    default boolean hasWork() {
        return false;
    }

    /** One grain (one section read, or less). */
    default void work() {}

    /** Current results, sorted (band, distance). */
    List<FinderRow> rows();
}
