package halsmapper.hytale.world;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.server.core.modules.entity.player.ChunkTracker;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.section.ChunkSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.storage.ViewSphere;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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
    private long loadedByUs;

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

    private void keep(ChunkStore cs, int cx, int cz) {
        for (int sy = 0; sy < HytaleChunks.SECTIONS; sy++) {
            Ref<ChunkStore> ref = cs.getChunkSectionReference(cx, sy, cz);
            if (ref != null && ref.isValid()) {
                ChunkSection s = cs.getStore().getComponent(ref, ChunkSection.getComponentType());
                if (s != null) s.resetKeepAlive();
                continue;
            }
            long k = HytaleChunks.key(cx, sy, cz);
            if (!pending.add(k)) continue;
            // No flags: POLL_STILL_NEEDED (16) would drop it, since no player's tracker needs it (CommandDeck's recipe §4).
            cs.getChunkSectionReferenceAsync(cx, sy, cz, 0).whenComplete((got, err) -> world.execute(() -> {
                pending.remove(k);
                if (err == null && got != null) loadedByUs++;
            }));
        }
    }
}
