package halsmapper.core.survey;

import halsmapper.core.directions.SurfaceSource;
import halsmapper.core.network.SurveyRecord;

import java.util.List;

/**
 * The {@link SurfaceSource} overland legs read (V1.2 §1.7), served from the survey's records (V1.1 §2.9.1, the
 * Surface part) where a chunk is surveyed, so a hunt on surveyed ground reads no world: {@link #ready} is true at
 * once there. Elsewhere (no record, a record from an older file without a Surface, or a chunk marked dirty since
 * it was surveyed) it asks the fallback, the world-reading surface. Landmarks always come from the fallback.
 *
 * <p>Read on the world's thread, where the store is changed: a record replaced between two reads only changes
 * which (equally valid) answer a later read gets.
 */
public final class SurveySurface implements SurfaceSource {
    private final SurveyStore store;
    private final int size;
    private final SurfaceSource fallback;

    /** {@code size}: the world's chunk (section) size in blocks. */
    public SurveySurface(SurveyStore store, int size, SurfaceSource fallback) {
        this.store = store;
        this.size = size;
        this.fallback = fallback;
    }

    /** The column's record when it can answer, else null. */
    private SurveyRecord record(int x, int z) {
        int cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size);
        SurveyRecord r = store.get(cx, cz);
        if (r == null || r.surface == null || r.size != size || store.isDirty(cx, cz)) return null;
        return r;
    }

    @Override
    public boolean ready(int x, int z) {
        return record(x, z) != null || fallback.ready(x, z);
    }

    @Override
    public int ground(int x, int z) {
        SurveyRecord r = record(x, z);
        return r != null ? r.heights.groundAt(x, z) : fallback.ground(x, z);
    }

    @Override
    public int top(int x, int z) {
        SurveyRecord r = record(x, z);
        return r != null ? r.heights.topAt(x, z) : fallback.top(x, z);
    }

    @Override
    public String surfaceFluid(int x, int z) {
        SurveyRecord r = record(x, z);
        return r != null ? r.surface.fluidAt(Math.floorMod(x, size), Math.floorMod(z, size)) : fallback.surfaceFluid(x, z);
    }

    @Override
    public String zone(int x, int z) {
        SurveyRecord r = record(x, z);
        return r != null ? r.surface.zoneAt(Math.floorMod(x, size), Math.floorMod(z, size)) : fallback.zone(x, z);
    }

    @Override
    public String biome(int x, int z) {
        SurveyRecord r = record(x, z);
        return r != null ? r.surface.biomeAt(Math.floorMod(x, size), Math.floorMod(z, size)) : fallback.biome(x, z);
    }

    @Override
    public List<Landmark> landmarks(int minX, int minZ, int maxX, int maxZ) {
        return fallback.landmarks(minX, minZ, maxX, maxZ);
    }

    @Override
    public boolean landmarksReady() {
        return fallback.landmarksReady();
    }
}
