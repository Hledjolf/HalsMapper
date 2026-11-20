package halsmapper.core.inventory;

/**
 * Port: the world's mod data files for the inventory ({@code inventory/<rx>_<rz>.hmi}, design README §6).
 * The core encodes and decodes; the adapter only moves bytes.
 */
public interface Store {
    /** The region file's bytes, or null when there is none. */
    byte[] readRegion(String world, int rx, int rz);

    void writeRegion(String world, int rx, int rz, byte[] data);
}
