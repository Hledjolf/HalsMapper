package halsmapper.core.inventory;

import java.util.ArrayList;
import java.util.List;

/**
 * Cells along a section's unknown faces (a neighbour that wasn't loaded) that may yet turn out exposed (V1.0 §1.4).
 * Kept with the cached summary in memory, so when the neighbour loads only that face is finished, without
 * re-reading the section. Not saved in {@code .hmi} files: after a restart such a section is read once more.
 */
public final class PendingCells {
    /** {local index, unknown-face bits, ore slot or -1}, one per cell. */
    public final List<int[]> cells = new ArrayList<>();
    /** The block key of each cell, in the same order. */
    public final List<String> keys = new ArrayList<>();
}
