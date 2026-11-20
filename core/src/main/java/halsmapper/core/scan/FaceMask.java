package halsmapper.core.scan;

/**
 * One boundary layer of a section: which cells are open (air or passable) and which hold fluid. Kept per
 * scanned section so a neighbour's exposure can be finished without reading the section again. Cells are
 * indexed (u, v) as {@link #index}: x faces (ly, lz), y faces (lz, lx), z faces (ly, lx).
 */
public final class FaceMask {
    private final long[] open;
    private final long[] fluid;
    public final int size;

    public FaceMask(int size) {
        this.size = size;
        int words = (size * size + 63) / 64;
        open = new long[words];
        fluid = new long[words];
    }

    /** All open (the sky above the world's top). */
    public static FaceMask allOpen(int size) {
        FaceMask m = new FaceMask(size);
        for (int i = 0; i < size * size; i++) m.setOpen(i);
        return m;
    }

    /** All closed (below the world's bottom). */
    public static FaceMask allClosed(int size) {
        return new FaceMask(size);
    }

    public void setOpen(int i) {
        open[i >>> 6] |= 1L << (i & 63);
    }

    public void setFluid(int i) {
        fluid[i >>> 6] |= 1L << (i & 63);
    }

    public boolean open(int i) {
        return (open[i >>> 6] & (1L << (i & 63))) != 0;
    }

    public boolean fluid(int i) {
        return (fluid[i >>> 6] & (1L << (i & 63))) != 0;
    }

    /** Exposes a neighbour: open or fluid. */
    public boolean exposes(int i) {
        return open(i) || fluid(i);
    }

    /** Face-cell index of local cell (lx, ly, lz) on a face of the given axis (0 x, 1 y, 2 z). */
    public static int index(int axis, int lx, int ly, int lz, int size) {
        switch (axis) {
            case 0: return ly * size + lz;
            case 1: return lz * size + lx;
            default: return ly * size + lx;
        }
    }
}
