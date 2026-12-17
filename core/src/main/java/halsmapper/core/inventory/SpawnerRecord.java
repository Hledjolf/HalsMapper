package halsmapper.core.inventory;

import halsmapper.core.geom.Pos;

/** A spawner in a chunk (V1.0 §2.2): a spawn marker, a block spawner or a prefab spawner (probe P5). */
public final class SpawnerRecord {
    public enum Kind {
        SPAWN_MARKER("marker"), BLOCK("block"), PREFAB("prefab");

        public final String id;

        Kind(String id) {
            this.id = id;
        }

        public static Kind byId(String id) {
            for (Kind k : values()) {
                if (k.id.equals(id)) return k;
            }
            return null;
        }
    }

    public final Kind kind;
    /** The spawn marker's id, the spawner block's key or the prefab spawner's prefab. */
    public final String id;
    public final Pos pos;
    /** What it spawns (NPC role or kind); null when not readable. */
    public final String npc;
    /** Respawn time in seconds; -1 when not readable. */
    public final int respawnSeconds;
    /** A spawn marker some suppressor silences now (read live, never saved; V1.1 §2.9.10). */
    public boolean suppressed;

    public SpawnerRecord(Kind kind, String id, Pos pos, String npc, int respawnSeconds) {
        this.kind = kind;
        this.id = id;
        this.pos = pos;
        this.npc = npc;
        this.respawnSeconds = respawnSeconds;
    }
}
