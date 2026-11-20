package halsmapper.core.find;

import java.util.Locale;

/** The finders (design V1.0 §3). PREFAB is the prefab package's; the rest are here. */
public enum FinderKind {
    ORE, STONE, FLUID, MOB, SPAWNER, PREFAB;

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static FinderKind byId(String id) {
        for (FinderKind k : values()) {
            if (k.id().equals(id)) return k;
        }
        return null;
    }
}
