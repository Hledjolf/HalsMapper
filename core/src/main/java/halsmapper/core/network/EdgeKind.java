package halsmapper.core.network;

import java.util.Locale;

/** Edge kinds (V1.1 §2.7). */
public enum EdgeKind {
    TUNNEL, WIDE_TUNNEL, DROP, CLIMB, SWIM, CRAWL, DOOR, OPENING, CORRIDOR, SURFACE;

    /** camelCase name used in files: tunnel, wideTunnel, drop, climb, swim, crawl, door, opening, corridor, surface. */
    public String id() {
        if (this == WIDE_TUNNEL) return "wideTunnel";
        return name().toLowerCase(Locale.ROOT);
    }

    public static EdgeKind byId(String id) {
        for (EdgeKind k : values()) {
            if (k.id().equals(id)) return k;
        }
        return null;
    }

    /** One-way: a drop can only be taken downwards. */
    public boolean oneWay() {
        return this == DROP;
    }
}
