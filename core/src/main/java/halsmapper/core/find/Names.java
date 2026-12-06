package halsmapper.core.find;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.lang.Lang;

import java.util.Locale;

/** Names for keys, in finder rows and in sentences. */
public final class Names {
    private Names() {}

    /**
     * A block's name for a list: the game's display name, else the key made readable. An ore loses its host rock:
     * "Copper Ore - Stone" is "Copper Ore", and without a display name so is "Ore_Copper_Stone" (1.0.1, HM-D070).
     * Other blocks keep their whole display name ("Black Build - Stairs").
     */
    public static String block(BlockTable bt, String key) {
        BlockInfo b = bt == null ? null : bt.byKey(key);
        String bare = bareKey(key);
        boolean ore = (b != null && b.cls == halsmapper.core.blocks.BlockClass.ORE) || bare.startsWith("Ore_");
        if (b != null && b.displayName != null && !b.displayName.isEmpty() && !b.displayName.equals(key)) {
            int dash = ore ? b.displayName.indexOf(" - ") : -1;
            return dash > 0 ? b.displayName.substring(0, dash).trim() : b.displayName;
        }
        if (ore && bare.startsWith("Ore_")) {
            int end = bare.indexOf('_', 4);
            String metal = end > 4 ? bare.substring(4, end) : bare.substring(4);
            if (!metal.isEmpty()) return metal + " Ore";
        }
        return readable(bare);
    }

    /**
     * {@link #block} for the middle of a sentence: "copper ore", "stone stalactite". The variant after " - " is for lists
     * ("Stone Stalactite - Large"); nobody says it (HM-D072).
     */
    public static String spoken(BlockTable bt, String key) {
        String n = block(bt, key);
        int dash = n.indexOf(" - ");
        return (dash > 0 ? n.substring(0, dash).trim() : n).toLowerCase(Locale.ROOT);
    }

    /** The key without a pack or folder prefix ("Hytale/Ore_Copper_Stone" -> "Ore_Copper_Stone"). */
    private static String bareKey(String key) {
        int slash = key.lastIndexOf('/');
        return slash >= 0 ? key.substring(slash + 1) : key;
    }

    /** {@code fluid.<key>} from the language files if present, else the key made readable ("Fluid_Water" -> "water"). */
    public static String fluid(Lang lang, String key) {
        if (lang != null && lang.has("fluid." + key)) return lang.get("fluid." + key);
        String k = key.startsWith("Fluid_") ? key.substring(6) : key;
        return readable(k).toLowerCase(Locale.ROOT);
    }

    /** Underscores to spaces: "Ore_Copper_Stone" -> "Ore Copper Stone". */
    public static String readable(String key) {
        return key.replace('_', ' ');
    }
}
