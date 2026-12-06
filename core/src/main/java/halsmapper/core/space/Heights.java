package halsmapper.core.space;

import halsmapper.core.world.Heightmap;
import halsmapper.core.world.WorldView;

import java.util.HashMap;
import java.util.Map;

/** Heightmaps by chunk for one job, computed once each from the job's {@link WorldView}. */
public final class Heights {
    private final WorldView view;
    private final Map<Long, Heightmap> maps = new HashMap<>();

    public Heights(WorldView view) {
        this.view = view;
    }

    public WorldView view() {
        return view;
    }

    public Heightmap at(int x, int z) {
        int size = view.sectionSize();
        int cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size);
        long k = ((long) cx << 32) ^ (cz & 0xffffffffL);
        Heightmap h = maps.get(k);
        if (h == null) {
            h = Heightmap.of(view, cx, cz);
            maps.put(k, h);
        }
        return h;
    }

    private final Map<Long, Heightmap.Builder> building = new HashMap<>();

    /** For sliced jobs: reads one section toward a column's heightmap; true once it's there ({@link #at} is then free). */
    public boolean ready(int x, int z) {
        int size = view.sectionSize();
        int cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size);
        long k = ((long) cx << 32) ^ (cz & 0xffffffffL);
        if (maps.containsKey(k)) return true;
        Heightmap.Builder b = building.computeIfAbsent(k, o -> new Heightmap.Builder(view, cx, cz));
        if (!b.step()) return false;
        maps.put(k, b.result());
        building.remove(k);
        return true;
    }

    /** Ground y at a column; {@link Heightmap#NONE} or {@link Heightmap#UNKNOWN} as the heightmap says. */
    public int ground(int x, int z) {
        return at(x, z).groundAt(x, z);
    }

    /** Under terrain: some terrain cell is above (x, y, z) in its column (V1.0 §7.1 "under cover"). */
    public boolean covered(int x, int y, int z) {
        int g = ground(x, z);
        return g != Heightmap.NONE && g != Heightmap.UNKNOWN && g > y;
    }

    /** No terrain above: open to the sky as far as caves are concerned (forest canopy and roofs don't count). */
    public boolean outside(int x, int y, int z) {
        int g = ground(x, z);
        if (g == Heightmap.UNKNOWN) return false;
        return g == Heightmap.NONE || y > g;
    }
}
