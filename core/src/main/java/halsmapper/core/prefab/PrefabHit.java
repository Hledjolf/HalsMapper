package halsmapper.core.prefab;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;

/**
 * One detected prefab placement (V1.0 §3.6), cached with its chunk record. Pieces of a modular feature are
 * hits; the finder merges them into features.
 */
public final class PrefabHit {
    /** The game's prefab name, e.g. {@code Mineshaft/Dry/Corridor_01}. */
    public final String prefab;
    /** The family it belongs to ({@code prefabfamilies.json}), e.g. {@code Mineshaft/Dry}. */
    public final String family;
    /** Where the signature's first anchor matched. */
    public final Pos anchor;
    /** Yaw in degrees: 0, 90, 180, 270. */
    public final int rotation;
    /** Mirrored placement (if the game mirrors; probe P7a). */
    public final boolean mirrored;
    /** Percent of the prefab's counted blocks still in place, 0-100. */
    public final int match;
    /** The placement's bounds in world coordinates. */
    public final Box bounds;
    /** Which tier found it: 1 entity fingerprint, 2 generator record, 3 block signature. */
    public final int tier;

    /** Counted (non-air, non-wildcard) blocks in the prefab; 0 when unknown (tiers 1 and 2). Weights a feature's match. */
    public final int blocks;
    /** Under the ground, from the generator's record (tier 2); null when not known. */
    public Boolean underground;

    public PrefabHit(String prefab, String family, Pos anchor, int rotation, boolean mirrored, int match, Box bounds, int tier) {
        this(prefab, family, anchor, rotation, mirrored, match, bounds, tier, 0);
    }

    public PrefabHit(String prefab, String family, Pos anchor, int rotation, boolean mirrored, int match, Box bounds, int tier, int blocks) {
        this.blocks = blocks;
        this.prefab = prefab;
        this.family = family;
        this.anchor = anchor;
        this.rotation = rotation;
        this.mirrored = mirrored;
        this.match = match;
        this.bounds = bounds;
        this.tier = tier;
    }

    @Override
    public String toString() {
        return prefab + "@" + anchor + " r" + rotation + (mirrored ? "m" : "") + " " + match + "% t" + tier;
    }
}
