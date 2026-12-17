package halsmapper.hytale.world;

import com.hypixel.hytale.builtin.adventure.memories.MemoriesPlugin;
import com.hypixel.hytale.builtin.adventure.memories.memories.Memory;
import com.hypixel.hytale.builtin.adventure.memories.memories.npc.NPCMemory;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.spawning.assets.spawnmarker.config.SpawnMarker;
import halsmapper.core.describe.Life;
import halsmapper.core.geom.Pos;
import halsmapper.core.inventory.SpawnerRecord;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Signs of life (V1.1 §4.3.7): the creatures that spawn near a place, from the spawn markers there (probe P17: markers
 * are what prefabs place; block spawners place blocks, and spawn beacons are almost unused), and whether a player knows
 * them. With KnowItAll that's its {@code knows}; without it, the game's own Memories, which are the whole server's: a
 * creature anyone has recorded counts as known.
 */
public final class HytaleLife implements Life {
    /** KnowItAll's answer, when it's installed; null otherwise. */
    public volatile BiPredicate<String, String> knowItAll;

    @Override
    public List<String> roles(String world, Pos at, int radius) {
        var w = Universe.get().getWorld(world);
        if (w == null) return List.of();
        List<SpawnerRecord> near = new ArrayList<>();
        long r2 = (long) radius * radius;
        for (SpawnerRecord r : new HytaleEntities(w).spawnMarkers()) {
            if (r.pos.dist2(at) <= r2) near.add(r);
        }
        near.sort((a, b) -> Long.compare(a.pos.dist2(at), b.pos.dist2(at)));
        List<String> out = new ArrayList<>();
        for (SpawnerRecord r : near) {
            SpawnMarker m = SpawnMarker.getAssetMap().getAsset(r.id);
            if (m == null || m.getWeightedConfigurations() == null) continue;
            m.getWeightedConfigurations().forEach(c -> {
                if (c.getNpc() != null && !c.getNpc().isEmpty() && !out.contains(c.getNpc())) out.add(c.getNpc());
            });
        }
        return out;
    }

    @Override
    public boolean knows(String player, String role) {
        BiPredicate<String, String> k = knowItAll;
        if (k != null) return k.test(player, role);
        return memories().contains(role);
    }

    private static Set<String> memories() {
        Set<String> roles = new HashSet<>();
        try {
            MemoriesPlugin p = MemoriesPlugin.get();
            if (p == null) return roles;
            for (Memory m : p.getRecordedMemories()) {
                if (m instanceof NPCMemory) roles.add(((NPCMemory) m).getNpcRole());
            }
        } catch (RuntimeException | LinkageError e) {
            // No Memories: nothing is known.
        }
        return roles;
    }
}
