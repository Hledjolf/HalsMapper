package halsmapper.core.network;

import java.util.Locale;

/** Node types (V1.1 §2.7). */
public enum NodeType {
    CHAMBER, JUNCTION, DEAD_END, ENTRANCE, SURFACE, RAVINE, ROOM;

    /** camelCase name used in files and the contract: chamber, junction, deadEnd, entrance, surface, ravine, room. */
    public String id() {
        switch (this) {
            case DEAD_END: return "deadEnd";
            default: return name().toLowerCase(Locale.ROOT);
        }
    }

    public static NodeType byId(String id) {
        for (NodeType t : values()) {
            if (t.id().equals(id)) return t;
        }
        return null;
    }
}
