package halsmapper.core.markers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One marker in the book (V1.0 §4.1, contract §3). {@link #pos} is the true position; {@link #drawX},
 * {@link #drawZ} is where the map shows it (the same for exact markers; offset for vague ones, never the true spot).
 */
public final class Marker {
    public final String id;
    public final String owner;
    /** The calling mod's id for API markers; null for markers players or operators made by command. */
    public final String modId;
    public final WorldPos pos;
    public final String label;
    public final String icon;
    public final boolean vague;
    /** Vague markers: the hint's radius in blocks; 0 for exact ones. */
    public final int radius;
    public final int drawX;
    public final int drawZ;
    /** Player UUIDs (as text) who see it; empty when it's for ops or all only. */
    public final List<String> players;
    public final boolean ops;
    public final boolean all;
    /** Clock millis when it stops showing and is dropped; 0 = until removed. */
    public final long expires;
    /** {@code manual}, {@code finder}, {@code dnc}, {@code quest}, {@code api}. */
    public final String source;
    public final long created;

    public Marker(String id, String owner, String modId, WorldPos pos, String label, String icon, boolean vague, int radius,
                  int drawX, int drawZ, List<String> players, boolean ops, boolean all, long expires, String source, long created) {
        this.id = id;
        this.owner = owner;
        this.modId = modId;
        this.pos = pos;
        this.label = label;
        this.icon = icon;
        this.vague = vague;
        this.radius = radius;
        this.drawX = drawX;
        this.drawZ = drawZ;
        this.players = Collections.unmodifiableList(new ArrayList<>(players));
        this.ops = ops;
        this.all = all;
        this.expires = expires;
        this.source = source;
        this.created = created;
    }

    public boolean expiredAt(long now) {
        return expires > 0 && now >= expires;
    }

    public boolean seenBy(String player, boolean isOp) {
        if (all) return true;
        if (ops && isOp) return true;
        return player != null && players.contains(player);
    }

    @Override
    public String toString() {
        return id + " '" + label + "' " + pos;
    }
}
