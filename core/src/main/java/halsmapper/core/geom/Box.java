package halsmapper.core.geom;

/** An inclusive block-aligned box, grown cell by cell. Starts empty. */
public final class Box {
    public int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
    public int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

    public Box() {}

    public Box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        this.minX = minX; this.minY = minY; this.minZ = minZ;
        this.maxX = maxX; this.maxY = maxY; this.maxZ = maxZ;
    }

    public boolean isEmpty() {
        return minX > maxX;
    }

    public void add(int x, int y, int z) {
        if (x < minX) minX = x;
        if (y < minY) minY = y;
        if (z < minZ) minZ = z;
        if (x > maxX) maxX = x;
        if (y > maxY) maxY = y;
        if (z > maxZ) maxZ = z;
    }

    public void add(Box b) {
        if (b.isEmpty()) return;
        add(b.minX, b.minY, b.minZ);
        add(b.maxX, b.maxY, b.maxZ);
    }

    public int sizeX() { return isEmpty() ? 0 : maxX - minX + 1; }
    public int sizeY() { return isEmpty() ? 0 : maxY - minY + 1; }
    public int sizeZ() { return isEmpty() ? 0 : maxZ - minZ + 1; }

    public long volume() {
        return (long) sizeX() * sizeY() * sizeZ();
    }

    public boolean contains(int x, int y, int z) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }

    /** True when the boxes overlap or lie within {@code gap} blocks of each other on every axis. */
    public boolean near(Box o, int gap) {
        return !isEmpty() && !o.isEmpty()
            && minX - gap <= o.maxX && o.minX - gap <= maxX
            && minY - gap <= o.maxY && o.minY - gap <= maxY
            && minZ - gap <= o.maxZ && o.minZ - gap <= maxZ;
    }

    public Pos min() { return new Pos(minX, minY, minZ); }
    public Pos max() { return new Pos(maxX, maxY, maxZ); }

    @Override
    public String toString() {
        return isEmpty() ? "empty" : "[" + minX + "," + minY + "," + minZ + " .. " + maxX + "," + maxY + "," + maxZ + "]";
    }
}
