package halsmapper.core.blocks;

/**
 * One block type as the core sees it. {@code id} is the game's runtime number (valid for one server run
 * only); {@code key} is the stable name every saved file uses.
 */
public final class BlockInfo {
    public final int id;
    public final String key;
    public final String displayName;
    public final BlockClass cls;
    /** Stops a player (V1.1 §1, column {@code blocksMovement}). Air and passable blocks don't. */
    public final boolean blocksMovement;
    /** Walls, floors, roofs, doors, windows (V1.1 §2.6). */
    public final boolean structural;

    /** Doors, gates, trapdoors (V1.1 §1, column {@code door}): the room analyzer's portals. */
    public final boolean door;

    public BlockInfo(int id, String key, String displayName, BlockClass cls, boolean blocksMovement, boolean structural) {
        this(id, key, displayName, cls, blocksMovement, structural, false);
    }

    /**
     * A block a fluid becomes by itself (lava cooling to {@code Rock_Magma_Cooled}, water freezing to
     * {@code Rock_Ice}), from {@code blockclasses.json}'s {@code fromFluid}: Detect New Construction counts it as
     * the fluid it was where a fluid is or was, so a cooled lava pool isn't reported as a floor someone built.
     */
    public final boolean fromFluid;
    /**
     * Its hitbox reaches outside its own cell (a large stalactite's is 2 blocks tall). Playtest 2026-11-16: the route
     * ran through cells the data says are air but such a hitbox fills, and the playtester had to break stalactites to pass. Set
     * by the adapter from the game's hitbox; the void analyzer then counts the cell it reaches into as filled.
     */
    public boolean protrudes;

    public BlockInfo(int id, String key, String displayName, BlockClass cls, boolean blocksMovement, boolean structural, boolean door) {
        this(id, key, displayName, cls, blocksMovement, structural, door, false);
    }

    public BlockInfo(int id, String key, String displayName, BlockClass cls, boolean blocksMovement, boolean structural, boolean door,
                     boolean fromFluid) {
        this.fromFluid = fromFluid;
        this.door = door;
        this.id = id;
        this.key = key;
        this.displayName = displayName;
        this.cls = cls;
        this.blocksMovement = blocksMovement;
        this.structural = structural;
    }

    /** Open = a player can be in it: air and passable blocks (grass, flowers, torches). */
    public boolean isOpen() {
        return !blocksMovement;
    }

    public boolean isAir() {
        return cls == BlockClass.AIR;
    }

    @Override
    public String toString() {
        return key + "(" + cls.id() + ")";
    }
}
