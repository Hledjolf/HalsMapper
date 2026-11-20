package halsmapper.core.scan;

import halsmapper.core.geom.Pos;

/** What to scan (design V1.0 §1.1). Summaries always carry every field; {@link #exposure} says whether the job must finish exposure along section faces before calling a section done. */
public final class ScanRequest {
    public final Pos centre;
    /** Chebyshev radius in chunks; default 4. */
    public int radiusChunks = 4;
    /** Bands above and below the centre's section; -1 = to the world's limit. */
    public int bandsUp = -1;
    public int bandsDown = -1;
    /** Finish exposure along faces, reading neighbours outside the scan if needed. */
    public boolean exposure = true;
    /** How long an unloaded chunk keeps the job waiting before it's reported "not loaded" (V1.0 §1.3). */
    public long parkMillis = 10L * 60 * 1000;
    /** False: unloaded chunks are reported at once instead of waited for. */
    public boolean waitForUnloaded = true;

    public ScanRequest(Pos centre) {
        this.centre = centre;
    }

    public ScanRequest radius(int chunks) {
        this.radiusChunks = chunks;
        return this;
    }

    public ScanRequest bands(int up, int down) {
        this.bandsUp = up;
        this.bandsDown = down;
        return this;
    }
}
