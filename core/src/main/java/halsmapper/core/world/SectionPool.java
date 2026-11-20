package halsmapper.core.world;

import java.util.ArrayList;
import java.util.List;

/**
 * Section buffers kept from one job to the next. A copy of a 32-block section is about 0.4 MB, and the survey's
 * analysis of one chunk reads its halo's sections afresh (about 50), so without this a server allocated gigabytes
 * for a 7 x 7-chunk area (3.4 GB in a test of the same size, 2026-11-11), and the collector's pauses landed in
 * whatever step the world thread was running (the self-test's 5-30 ms steps). Safe to share between threads.
 *
 * <p>A buffer taken may hold another section's cells: the reader overwrites every cell ({@link ChunkSource#read}
 * resets the buffer first). A buffer given back must not be used by its giver again.
 */
public final class SectionPool {
    /** The pool the survey's analyses and stitches share: at most 64 buffers (about 27 MB of 32-block sections). */
    public static final SectionPool SHARED = new SectionPool(64);

    private final int max;
    private final List<SectionData> free = new ArrayList<>();

    public SectionPool(int max) {
        this.max = max;
    }

    /** A buffer of this size: a kept one, or a new one. */
    public synchronized SectionData take(int size) {
        for (int i = free.size() - 1; i >= 0; i--) {
            if (free.get(i).size == size) return free.remove(i);
        }
        return new SectionData(size);
    }

    /** Keeps a buffer for later, while there's room. */
    public synchronized void give(SectionData s) {
        if (s != null && free.size() < max) free.add(s);
    }

    /** Buffers kept now. */
    public synchronized int kept() {
        return free.size();
    }
}
