package halsmapper.core.markers;

import halsmapper.core.geom.Pos;

import java.util.LinkedHashMap;
import java.util.Map;

/** A block position in a named world: the contract's {@code Pos} (§1.3) on the core side. */
public final class WorldPos {
    public final String world;
    public final int x;
    public final int y;
    public final int z;

    public WorldPos(String world, int x, int y, int z) {
        this.world = world;
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public static WorldPos of(String world, Pos p) {
        return new WorldPos(world, p.x, p.y, p.z);
    }

    public Pos pos() {
        return new Pos(x, y, z);
    }

    /** {"world", "x", "y", "z"}, as the contract writes it. */
    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("world", world);
        m.put("x", (long) x);
        m.put("y", (long) y);
        m.put("z", (long) z);
        return m;
    }

    /** Null when the value isn't a position with a world name and whole x, y, z. */
    public static WorldPos fromJson(Object v) {
        if (!(v instanceof Map)) return null;
        Map<?, ?> m = (Map<?, ?>) v;
        Object w = m.get("world"), x = m.get("x"), y = m.get("y"), z = m.get("z");
        if (!(w instanceof String) || ((String) w).isEmpty()) return null;
        if (!(x instanceof Long) || !(y instanceof Long) || !(z instanceof Long)) return null;
        return new WorldPos((String) w, (int) (long) (Long) x, (int) (long) (Long) y, (int) (long) (Long) z);
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof WorldPos)) return false;
        WorldPos p = (WorldPos) o;
        return p.world.equals(world) && p.x == x && p.y == y && p.z == z;
    }

    @Override
    public int hashCode() {
        return ((world.hashCode() * 31 + x) * 31 + y) * 31 + z;
    }

    @Override
    public String toString() {
        return world + ":" + x + "," + y + "," + z;
    }
}
