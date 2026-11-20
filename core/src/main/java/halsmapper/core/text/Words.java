package halsmapper.core.text;

import halsmapper.core.geom.Compass;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;

/**
 * Shared phrasing: friendly distances (V1.2 §1.4; 1 pace = 1 block) and where something is relative to the
 * player ("12 paces north-east, 3 below you"). Keys are in {@code lang/en-US/common.json}.
 */
public final class Words {
    private Words() {}

    /** Rounds as V1.2 §1.4: under 10 to 1, under 30 to 5, under 100 to 10, above that to 25. */
    public static int roundPaces(int paces) {
        int p = Math.abs(paces);
        if (p < 10) return p;
        if (p < 30) return (int) (Math.round(p / 5.0) * 5);
        if (p < 100) return (int) (Math.round(p / 10.0) * 10);
        return (int) (Math.round(p / 25.0) * 25);
    }

    /** True when rounding changed the number (the text then says "about"). */
    public static boolean rounded(int paces) {
        return roundPaces(paces) != Math.abs(paces);
    }

    /** "about 15 paces" / "3 paces" / "1 pace". */
    public static String paces(Lang lang, int paces) {
        int r = roundPaces(paces);
        String n = lang.get(r == 1 ? "common.pace" : "common.paces", "n", r);
        return rounded(paces) ? lang.get("common.about", "x", n) : n;
    }

    /** The compass word for a horizontal offset, e.g. "north-east". */
    public static String direction(Lang lang, int dx, int dz) {
        return lang.get("dir." + Compass.POINTS[Compass.point(Compass.heading(dx, dz))]);
    }

    /** The vertical part: "at your level", "3 below you", "12 above you". */
    public static String level(Lang lang, int dy) {
        if (Math.abs(dy) <= 1) return lang.get("common.atLevel");
        return lang.get(dy < 0 ? "common.below" : "common.above", "n", Math.abs(dy));
    }

    /** "12 paces north-east, 3 below you", from the player to the target. "here" when within a block. */
    public static String where(Lang lang, Pos from, Pos to) {
        int dx = to.x - from.x, dy = to.y - from.y, dz = to.z - from.z;
        int flat = (int) Math.round(Math.sqrt((double) dx * dx + (double) dz * dz));
        if (flat <= 1 && Math.abs(dy) <= 1) return lang.get("common.here");
        String lv = level(lang, dy);
        if (flat <= 1) return lv;
        return lang.get("common.where", "dist", paces(lang, flat), "dir", direction(lang, dx, dz), "level", lv);
    }
}
