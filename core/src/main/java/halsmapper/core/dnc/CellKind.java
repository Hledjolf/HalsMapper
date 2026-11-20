package halsmapper.core.dnc;

/** How one cell changed (V1.0 §6.2). "Empty" means air; passable blocks such as torches count as placed. */
public enum CellKind {
    /** Empty, now a block. */
    PLACED,
    /** A block, now empty. */
    REMOVED,
    /** A block, now another block. */
    REPLACED,
    /** Fluid where there was none, or a different fluid (only when fluids are compared). */
    FLUID_ADDED,
    /** Fluid gone (only when fluids are compared). */
    FLUID_REMOVED;

    /** Which cluster group a kind joins (§6.3: placed and replaced together, removed separately). */
    public Group group() {
        switch (this) {
            case PLACED:
            case REPLACED:
                return Group.BUILT;
            case REMOVED:
                return Group.DUG;
            default:
                return Group.FLUID;
        }
    }

    public enum Group { BUILT, DUG, FLUID }
}
