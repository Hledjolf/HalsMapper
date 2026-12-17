package hledjolf.halsmapper.api;

import java.util.List;

/**
 * One placement the world generator put down: a {@code placements} or {@code placementsNear} result (contract §5c,
 * proposed for 1.2, published from Hal's Mapper 1.1). A placement is history: it stays listed after players change the
 * ground, and {@code integrity} says how much is left.
 *
 * <ul>
 *   <li>{@code yaw}: 0, 90, 180 or 270. {@code mirror}: always false from Hal's Mapper 1.1, whose generator never mirrors.
 *   <li>{@code parent}: the index, in the same answer, of the placement whose spawner block placed this one, or null. Follow
 *       it up to the placement with none for the whole place. Both calls include the parents of what they return.
 *   <li>{@code boundsMin}, {@code boundsMax}: the box its own blocks fill, corners included.
 *   <li>{@code columnShifts}: for a placement fitted to the slope, each column that moved, in the prefab's own frame;
 *       empty otherwise.
 *   <li>{@code underground}: its top lies below the generator's ground height there; null until worked out.
 *   <li>{@code integrity}: the share of its own blocks still in place, 0 to 1; null until measured.
 *   <li>{@code locale}: Proscenium's locale, once registered; otherwise null.
 * </ul>
 */
public record PlacementResult(String prefab, Pos origin, int yaw, boolean mirror, Integer parent, Pos boundsMin,
                              Pos boundsMax, boolean fitted, List<ColumnShift> columnShifts, Boolean underground,
                              Double integrity, String locale) {
    public PlacementResult {
        columnShifts = columnShifts == null ? List.of() : List.copyOf(columnShifts);
    }

    /** A column of a fitted placement that moved {@code dy} blocks, at {@code x}, {@code z} in the prefab's own frame. */
    public record ColumnShift(int x, int z, int dy) {}
}
