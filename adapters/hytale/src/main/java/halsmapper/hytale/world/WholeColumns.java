package halsmapper.hytale.world;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.server.core.modules.entity.player.ChunkTracker;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.section.ChunkSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.storage.ViewSphere;

import com.hypixel.hytale.math.util.ChunkUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps whole the columns a player's view reaches, as Hytale 0.7.7 did. Hytale 0.8.1 loads sections in a sphere around
 * each player (a column's half-height there is {@code sqrt(r² - dx² - dz²)} sections), so beside the player's own
 * column the top or bottom sections are missing. Hal's Mapper reads a column top to bottom and counts a column loaded
 * only when all its sections are ({@link HytaleChunks#isLoaded}), so without this nothing near a player but their own
 * column could be surveyed, and a hunt's chest found no standing cell (CD-271).
 *
 * <p>Once a second, on the world's thread: every column inside a player's view circle gets its missing sections
 * loaded, and their keep-alive reset (the game unloads a section about 7.5 s after the last reset). Sections inside
 * the sphere are the player's; the game keeps them. When the player moves on, the reset stops and the game unloads
 * the rest as before.
 */
public final class WholeColumns {
    private final World world;
    /** Sections asked for and not yet answered, by {@link HytaleChunks#key}. */
    private final Set<Long> pending = new HashSet<>();
    /** When a section load failed, by column index: such a column is left alone for {@link #FAILED_BACKOFF_MS}. */
    private final Map<Long, Long> failed = new HashMap<>();
    static final long FAILED_BACKOFF_MS = 5 * 60_000L;
    private long loadedByUs;
    private long failures;
    private long asked;

    public WholeColumns(World world) {
        this.world = world;
    }

    /** Sections this has loaded since the server started, for the log and the self-test. */
    public long loadedByUs() {
        return loadedByUs;
    }

    /** Players' view spheres in this world. On the world's thread. */
    public List<ViewSphere> spheres() {
        List<ViewSphere> out = new ArrayList<>();
        for (PlayerRef p : world.getPlayerRefs()) {
            ChunkTracker t = p.getChunkTracker();
            ViewSphere v = t == null ? null : t.getViewSphere();
            if (v != null) out.add(v);
        }
        return out;
    }

    /** One round for the players' spheres. On the world's thread. */
    public void round() {
        round(spheres());
    }

    /** One round for the given spheres (the self-test passes its stand-in player's). On the world's thread. */
    public void round(List<ViewSphere> spheres) {
        if (spheres.isEmpty()) return;
        ChunkStore cs = world.getChunkStore();
        Set<Long> done = new HashSet<>();
        for (ViewSphere v : spheres) {
            int r = (int) Math.floor(Math.sqrt(v.radiusSq()));
            for (int cx = v.x() - r; cx <= v.x() + r; cx++) {
                for (int cz = v.z() - r; cz <= v.z() + r; cz++) {
                    if (v.columnHalfHeight(cx, cz) < 0 || !done.add(HytaleChunks.key(cx, 0, cz))) continue;
                    keep(cs, cx, cz);
                }
            }
        }
    }

    /**
     * Asks only for sections of a column that is loaded now, and never for one whose section load failed in the last
     * {@link #FAILED_BACKOFF_MS}. The game's {@code getChunkSectionReferenceAsync} holds the section's write lock while it
     * hangs a failure handler on the column's load; if that load has already failed (a chunk that can't be read, such
     * as one naming a block or asset a removed mod gave), the handler runs at once, on this thread, and waits for the
     * same lock for ever, and the world stops. A loaded column answers at once with its reference, so the handler
     * never runs. Seen on Hytale 0.8.3 (CD-364, WJB-013).
     */
    private void keep(ChunkStore cs, int cx, int cz) {
        long col = ChunkUtil.indexChunk(cx, cz);
        Ref<ChunkStore> column = cs.getChunkReference(col);
        if (column == null || !column.isValid()) return;
        Long failedAt = failed.get(col);
        if (failedAt != null) {
            if (System.currentTimeMillis() - failedAt < FAILED_BACKOFF_MS) return;
            failed.remove(col);
        }
        for (int sy = 0; sy < HytaleChunks.SECTIONS; sy++) {
            Ref<ChunkStore> ref = cs.getChunkSectionReference(cx, sy, cz);
            if (ref != null && ref.isValid()) {
                ChunkSection s = cs.getStore().getComponent(ref, ChunkSection.getComponentType());
                if (s != null) s.resetKeepAlive();
                continue;
            }
            long k = HytaleChunks.key(cx, sy, cz);
            if (!pending.add(k)) continue;
            asked++;
            // No flags: POLL_STILL_NEEDED (16) would drop it, since no player's tracker needs it (CommandDeck's recipe §4).
            cs.getChunkSectionReferenceAsync(cx, sy, cz, 0).whenComplete((got, err) -> world.execute(() -> {
                pending.remove(k);
                if (err == null && got != null) loadedByUs++;
                else if (err != null && failed.put(col, System.currentTimeMillis()) == null) failures++;
            }));
        }
    }

    /** Sections this has asked the game for since the server started, answered or not. */
    public long asked() {
        return asked;
    }

    /** Columns whose section load failed since the server started, for the log and the self-test. */
    public long failures() {
        return failures;
    }
}
