package halsmapper.core.directions;

import halsmapper.core.world.Heightmap;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link SurfaceSource} over a {@link WorldView}: heightmaps per chunk (cached), the fluid just above the ground,
 * and the environment key at the ground cell. Landmarks are whatever the caller adds.
 */
public final class WorldSurface implements SurfaceSource {
    private final WorldView view;
    private final Map<Long, Heightmap> maps = new HashMap<>();
    private final List<Landmark> landmarks = new ArrayList<>();

    public WorldSurface(WorldView view) {
        this.view = view;
    }

    public WorldSurface addLandmark(Landmark l) {
        landmarks.add(l);
        return this;
    }

    private Heightmap map(int x, int z) {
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

    /** The column's chunk heightmaps, a section read per call; the fluid and zone cells come with them. */
    @Override
    public boolean ready(int x, int z) {
        int size = view.sectionSize();
        int cx = Math.floorDiv(x, size), cz = Math.floorDiv(z, size);
        long k = ((long) cx << 32) ^ (cz & 0xffffffffL);
        if (maps.containsKey(k)) return true;
        Heightmap.Builder b = building.get(k);
        if (b == null) {
            b = new Heightmap.Builder(view, cx, cz);
            building.put(k, b);
        }
        if (!b.step()) return false;
        maps.put(k, b.result());
        building.remove(k);
        return true;
    }

    @Override
    public int ground(int x, int z) {
        return map(x, z).groundAt(x, z);
    }

    @Override
    public int top(int x, int z) {
        return map(x, z).topAt(x, z);
    }

    @Override
    public String surfaceFluid(int x, int z) {
        int g = ground(x, z);
        if (g == Heightmap.NONE || g == Heightmap.UNKNOWN) return null;
        int f = view.fluid(x, g + 1, z);
        if (f == 0) return null;
        return view.source().fluids().key(f);
    }

    @Override
    public String zone(int x, int z) {
        int g = ground(x, z);
        if (g == Heightmap.NONE || g == Heightmap.UNKNOWN) return null;
        SectionData s = view.sectionAt(x, g, z);
        if (s == null) return null;
        int size = view.sectionSize();
        int e = s.env[s.index(Math.floorMod(x, size), Math.floorMod(g, size), Math.floorMod(z, size))];
        return e == 0 ? null : view.source().environments().key(e);
    }

    @Override
    public List<Landmark> landmarks(int minX, int minZ, int maxX, int maxZ) {
        List<Landmark> out = new ArrayList<>();
        for (Landmark l : landmarks) {
            if (l.pos.x >= minX && l.pos.x <= maxX && l.pos.z >= minZ && l.pos.z <= maxZ) out.add(l);
        }
        return out;
    }
}
