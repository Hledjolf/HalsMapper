package halsmapper.core.describe;

import halsmapper.core.json.Json;

import java.util.Map;

/**
 * The site describer's sizes and scores (design V1.1 §4.1a), from {@code describer.json} (mod data, operator-tunable).
 * Every setting is a whole number; unknown keys are refused so a typo doesn't silently keep a default.
 */
public final class DescriberConfig {
    /** Chamber size by peak radius in blocks: small below {@code chamberSmall}, large from {@code chamberLarge}, huge from {@code chamberHuge}. */
    public int chamberSmall = 3;
    public int chamberLarge = 6;
    public int chamberHuge = 10;
    /** Room size by floor area in cells, the same way. */
    public int roomSmall = 12;
    public int roomLarge = 40;
    public int roomHuge = 100;
    /** "low" when height times this is at most the width. */
    public int lowRatio = 3;
    /** "tall" when height is at least the width and at least this. */
    public int tallMin = 6;
    /** A block fact needs share here / share in the region at least this, and at least {@code distinctMinCells} cells. */
    public int distinctRatio = 3;
    public int distinctMinCells = 6;
    /** Ore, light and container classes score this many times more. */
    public int classMultiplier = 2;
    /** A pool needs this many cells; it scores {@code poolScore}, times {@code lavaMultiplier} for lava. */
    public int poolMinCells = 4;
    public int poolScore = 6;
    public int lavaMultiplier = 3;
    /** A furnishing class scores this plus its count. */
    public int furnishingBase = 4;
    /** Spawners (operators and quests only). */
    public int spawnerScore = 5;
    /** Facts named after the shape. */
    public int maxFacts = 2;
    /**
     * A fact a neighbouring node shares (within one edge) keeps this percentage of its score (V1.1 section 4.1, "Different from
     * its neighbours": x0.25). 1.0.1: "copper ore and cobwebs" in every chamber of a cave.
     */
    public int neighbourSharedPercent = 25;

    public static DescriberConfig defaults() {
        return new DescriberConfig();
    }

    /** Defaults overridden by the given JSON text. */
    public static DescriberConfig parse(String jsonText) {
        DescriberConfig c = new DescriberConfig();
        Map<String, Object> m = Json.parseObject(jsonText);
        for (Map.Entry<String, Object> e : m.entrySet()) {
            String k = e.getKey();
            if (k.equals("schema") || k.equals("about")) continue;
            Object v = e.getValue();
            if (!(v instanceof Long)) throw new Json.ParseException(k + " must be a whole number");
            long n = (Long) v;
            if (n < 0 || n > 1000000) throw new Json.ParseException(k + " out of range");
            if (!c.set(k, (int) n)) throw new Json.ParseException("unknown describer setting " + k);
        }
        return c;
    }

    private boolean set(String k, int n) {
        switch (k) {
            case "chamberSmall": chamberSmall = n; return true;
            case "chamberLarge": chamberLarge = n; return true;
            case "chamberHuge": chamberHuge = n; return true;
            case "roomSmall": roomSmall = n; return true;
            case "roomLarge": roomLarge = n; return true;
            case "roomHuge": roomHuge = n; return true;
            case "lowRatio": lowRatio = n; return true;
            case "tallMin": tallMin = n; return true;
            case "distinctRatio": distinctRatio = n; return true;
            case "distinctMinCells": distinctMinCells = n; return true;
            case "classMultiplier": classMultiplier = n; return true;
            case "poolMinCells": poolMinCells = n; return true;
            case "poolScore": poolScore = n; return true;
            case "lavaMultiplier": lavaMultiplier = n; return true;
            case "furnishingBase": furnishingBase = n; return true;
            case "spawnerScore": spawnerScore = n; return true;
            case "maxFacts": maxFacts = n; return true;
            case "neighbourSharedPercent": neighbourSharedPercent = n; return true;
            default: return false;
        }
    }
}
