package halsmapper.core.find;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.lang.Lang;

import java.util.Locale;

/** Display names for keys in finder rows. */
public final class Names {
    private Names() {}

    /** The game's display name for a block key, else the key made readable. */
    public static String block(BlockTable bt, String key) {
        BlockInfo b = bt == null ? null : bt.byKey(key);
        if (b != null && b.displayName != null && !b.displayName.isEmpty() && !b.displayName.equals(key)) return b.displayName;
        return readable(key);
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
