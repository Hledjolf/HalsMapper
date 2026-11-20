package halsmapper.core.hunt;

import halsmapper.core.geom.Pos;

/**
 * What the adapter must do for a hunt, as {@link HuntRunner} decides it. The adapter turns these into chat lines,
 * marker book calls, particles, item metadata and block changes.
 */
public final class HuntEvent {
    public enum Type {
        /** A checkpoint was reached. {@code visible} says whether the hunter is told (Medium ticks, Easy lights). */
        CHECKPOINT,
        /** Easy: show the glow at {@code pos} to the hunter only. */
        GLOW,
        /** Easy: put one marker at {@code pos} (owner {@code owner}, icon quest). */
        MARKER_ADD,
        /** Easy: remove every marker under {@code owner}. */
        MARKER_REMOVE,
        /** The note's unlocked text changed: rewrite the hunter's note (metadata in {@code note}). */
        NOTE_UPDATE,
        /** The hunter found the treasure. */
        FOUND,
        /** Someone else opened the chest first. */
        TAKEN
    }

    public final Type type;
    public final String hunt;
    public final String player;
    public Pos pos;
    public int index;
    public boolean visible;
    public String owner;
    public java.util.Map<String, Object> note;

    public HuntEvent(Type type, String hunt, String player) {
        this.type = type;
        this.hunt = hunt;
        this.player = player;
    }

    @Override
    public String toString() {
        return type + (pos != null ? "@" + pos : "") + (type == Type.CHECKPOINT ? " #" + index + (visible ? "" : " (silent)") : "");
    }
}
