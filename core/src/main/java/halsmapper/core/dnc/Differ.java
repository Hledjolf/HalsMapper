package halsmapper.core.dnc;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.world.SectionData;

import java.util.Arrays;

/**
 * Compares one live section with its baseline cell by cell (V1.0 §6.2).
 *
 * <p>"Empty" is read as air: a cell that was air and now holds a passable block (a torch, a ladder) counts as
 * placed. Air is neutral for the ignore list, so a cell is dropped when each side is air or an ignored class
 * (grass growing or harvested, leaves decaying); a plant turned to stone is kept.
 */
public final class Differ {
    private Differ() {}

    /**
     * The fast path: true when the two sections hold the same blocks (and fluids, when compared). An exact
     * array comparison, which costs no more than hashing both and can't collide.
     */
    public static boolean same(SectionData live, SectionData base, boolean fluids) {
        if (base == null) return allAir(live);
        if (!Arrays.equals(live.blocks, base.blocks)) return false;
        return !fluids || Arrays.equals(live.fluids, base.fluids);
    }

    private static boolean allAir(SectionData s) {
        for (int b : s.blocks) {
            if (b != 0) return false;
        }
        return true;
    }

    /**
     * Adds every change in this section to {@code out}. {@code base} null means the baseline holds no section
     * here (all air, no fluid). Returns how many cells were added.
     */
    public static int diff(SectionData live, SectionData base, BlockTable table, DncSettings settings, ChangeSet out) {
        if (same(live, base, settings.compareFluids)) return 0;
        int size = live.size;
        int ox = live.originX(), oy = live.originY(), oz = live.originZ();
        int added = 0;
        for (int ly = 0; ly < size; ly++) {
            for (int lz = 0; lz < size; lz++) {
                for (int lx = 0; lx < size; lx++) {
                    int i = live.index(lx, ly, lz);
                    int now = live.blocks[i];
                    int was = base == null ? 0 : base.blocks[i];
                    boolean blockChanged = false;
                    if (now != was) {
                        BlockInfo n = table.get(now), o = table.get(was);
                        if (!settings.ignored(o.cls, n.cls) && !fluidsOwn(live, base, lx, ly, lz, o, n, table, settings)) {
                            CellKind kind;
                            if (o.isAir()) kind = CellKind.PLACED;
                            else if (n.isAir()) kind = CellKind.REMOVED;
                            else kind = CellKind.REPLACED;
                            if (!(o.isAir() && n.isAir())) {
                                out.add(new ChangeSet.Change(ox + lx, oy + ly, oz + lz, kind, kind == CellKind.REMOVED ? 0 : now));
                                added++;
                                blockChanged = true;
                            }
                        }
                    }
                    if (settings.compareFluids && !blockChanged) {
                        int fNow = live.fluids[i];
                        int fWas = base == null ? 0 : base.fluids[i];
                        if (fNow != fWas) {
                            CellKind kind = fNow == 0 ? CellKind.FLUID_REMOVED : CellKind.FLUID_ADDED;
                            out.add(new ChangeSet.Change(ox + lx, oy + ly, oz + lz, kind, fNow));
                            added++;
                        }
                    }
                }
            }
        }
        return added;
    }

    /**
     * A fluid's own change, natural while fluids are on the ignore list (README §7 and §9 item 2): lava cooled to
     * its rock, water frozen to ice, or such a block gone back to open space. The block that came or went is one a
     * fluid becomes by itself ({@link BlockInfo#fromFluid}, from {@code blockclasses.json}); counted as the fluid,
     * the change must be one the ignore list drops (so cooled magma in place of stone is still reported); and a
     * fluid must be, or have been, in the cell or beside it, in the live world or the baseline (live lava is placed
     * after generation, so the baseline alone can miss it). A player's ice wall in open air has no fluid by it and
     * is still reported.
     *
     * <p>Self-test, 2026-11-11: an untouched area reported "a floor of cooled magma, about 4 by 3, 108 below you".
     */
    static boolean fluidsOwn(SectionData live, SectionData base, int lx, int ly, int lz, BlockInfo o, BlockInfo n, BlockTable table,
                             DncSettings settings) {
        if (!(o.fromFluid || n.fromFluid) || !settings.ignore.contains(BlockClass.FLUID)) return false;
        BlockClass oc = o.fromFluid ? BlockClass.FLUID : o.cls, nc = n.fromFluid ? BlockClass.FLUID : n.cls;
        if (!settings.ignored(oc, nc)) return false;
        return fluidAt(live, lx, ly, lz, table, true) || (base != null && fluidAt(base, lx, ly, lz, table, true));
    }

    private static final int[][] SIDES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    /** A fluid (or a fluid block) in the cell or, with {@code sides}, a face neighbour within the section. */
    private static boolean fluidAt(SectionData d, int lx, int ly, int lz, BlockTable table, boolean sides) {
        int i = d.index(lx, ly, lz);
        if (d.fluids[i] != 0 || table.get(d.blocks[i]).cls == BlockClass.FLUID) return true;
        if (!sides) return false;
        for (int[] s : SIDES) {
            int x = lx + s[0], y = ly + s[1], z = lz + s[2];
            if (x < 0 || y < 0 || z < 0 || x >= d.size || y >= d.size || z >= d.size) continue;
            if (fluidAt(d, x, y, z, table, false)) return true;
        }
        return false;
    }
}
