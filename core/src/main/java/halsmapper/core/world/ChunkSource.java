package halsmapper.core.world;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;

/**
 * Port: the world's blocks, as the adapter gives them to the core (design README §5). A chunk is a column of
 * sections, each {@link #sectionSize()} cubed. Chunk coordinates are section-size units on x and z; section
 * y runs from {@link #minSection()} to {@link #maxSection()} inclusive.
 */
public interface ChunkSource {
    int sectionSize();

    int minSection();

    int maxSection();

    /** In memory now. 1.0 scans only loaded chunks (V1.0 §1.3); reading never forces a load. */
    boolean isLoaded(int cx, int cz);

    /**
     * Copies one section into {@code out} (which the call resets first). False when the chunk isn't loaded or
     * the section is outside the world; {@code out} is then undefined.
     */
    boolean read(int cx, int sy, int cz, SectionData out);

    BlockTable blocks();

    NameTable fluids();

    NameTable environments();

    /** The server build, for cache invalidation (V1.0 §2.4). */
    String build();
}
