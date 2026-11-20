package halsmapper.core.directions;

import halsmapper.core.geom.Pos;

import java.util.List;

/**
 * Port: what overland legs (design V1.2 §1.7) read about the surface. The adapter fills it from the inventory's
 * heightmaps and surface data (probe P12 decides where zones come from); {@link WorldSurface} fills it from a
 * {@link halsmapper.core.world.WorldView} for tests and as a fallback.
 */
public interface SurfaceSource {
    /** Highest terrain cell (V1.0 §2.2 {@code ground}), or {@link halsmapper.core.world.Heightmap#NONE}/UNKNOWN. */
    int ground(int x, int z);

    /** Highest movement-blocking cell ({@code top}): above ground where trees or buildings stand. */
    int top(int x, int z);

    /** The fluid key in the cell just above the ground, or null when it's dry (or unknown). */
    String surfaceFluid(int x, int z);

    /** The zone at the surface (Hytale: the generator's zone name, e.g. {@code Zone1_...}), or null when unknown. */
    String zone(int x, int z);

    /**
     * The biome at the surface (Hytale: the generator's biome name), or null when unknown. Biome families (the name
     * before the first underscore) drive zone changes, forests and river valleys: {@code River_*} biomes count as
     * river even where the water is too narrow to sample; names containing Forest or Woods count as forest; names
     * containing Ocean or Sea mark sea, not lake.
     */
    default String biome(int x, int z) {
        return null;
    }

    /** Named landmarks in the box (prefab features: a village, a ruin, a tower), nearest-first not required. */
    List<Landmark> landmarks(int minX, int minZ, int maxX, int maxZ);

    /**
     * For a sliced job on the game thread: works toward answering everything about column (x, z) at once (its
     * heights, fluid, zone and biome) and says whether it can now. False after one bounded piece of work (a section
     * read, a look at a pending generator answer): call again on a later grain. Default: always ready.
     */
    default boolean ready(int x, int z) {
        return true;
    }

    /** Like {@link #ready} for {@link #landmarks}. Default: always ready. */
    default boolean landmarksReady() {
        return true;
    }

    /** A named thing to make for. {@code name} is already words ("the ruined tower"). */
    final class Landmark {
        public final String name;
        public final Pos pos;
        /** The landmark's top y, for "can it be seen". */
        public final int topY;

        public Landmark(String name, Pos pos, int topY) {
            this.name = name;
            this.pos = pos;
            this.topY = topY;
        }

        @Override
        public String toString() {
            return name + "@" + pos;
        }
    }
}
