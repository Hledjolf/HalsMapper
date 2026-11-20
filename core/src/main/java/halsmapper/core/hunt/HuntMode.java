package halsmapper.core.hunt;

import halsmapper.core.directions.Directions;

import java.util.Locale;

/**
 * Easy, Medium and Hard (design V1.2 §2.6): one implementation, five switches: checkpoint feedback, treasure,
 * note, distance ({@link HuntSettings#rule}) and style.
 */
public enum HuntMode {
    EASY(Feedback.LIGHT_MARKER, Treasure.OPEN, Note.BY_STANZA, Directions.DETAILED),
    /**
     * The chest's X, Y, Z and nothing else (V1.2 §2.6, 2026-11-16): no lights, markers, checkpoint messages or
     * note; the chest in the open, at Easy's distance.
     */
    MEDIUM(Feedback.NONE, Treasure.OPEN, Note.NONE, Directions.DETAILED),
    HARD(Feedback.NONE, Treasure.BURIED_QUIET, Note.WHOLE, Directions.RIDDLE),
    /**
     * Easy for testing the words alone (V1.2 §2.6, {@code easy-words}): Easy's distance and open chest, the note by
     * stanza, but no glow and no markers; reaching a checkpoint still says so in chat.
     */
    EASY_WORDS(Feedback.TICK, Treasure.OPEN, Note.BY_STANZA, Directions.DETAILED);

    /** What the hunter sees at each node: nothing, a tick on the step list, or a light and a map marker. */
    public enum Feedback { NONE, TICK, LIGHT_MARKER }

    /**
     * Where the chest goes: buried under an unusual mark on the floor (Medium), buried under a quiet mark that
     * replaces the floor block and that only the note names (Hard, 2026-11-12), or in the open. {@code BURIED} (no
     * mark) is kept for old saves only: a buried chest always has a mark (V1.2 §2.2).
     */
    public enum Treasure { BURIED, BURIED_MARK, BURIED_QUIET, OPEN }

    /** The written note: whole from the start (Hard: no clue confirms the last), or a stanza per checkpoint. */
    public enum Note { WHOLE, BY_STANZA, NONE }

    public final Feedback checkpointFeedback;
    public final Treasure treasure;
    public final Note note;
    public final String defaultStyle;

    HuntMode(Feedback f, Treasure t, Note n, String style) {
        this.checkpointFeedback = f;
        this.treasure = t;
        this.note = n;
        this.defaultStyle = style;
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    public static HuntMode byId(String id) {
        for (HuntMode m : values()) {
            if (m.id().equals(id)) return m;
        }
        return null;
    }

    public boolean buried() {
        return treasure != Treasure.OPEN;
    }
}
