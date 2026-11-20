package halsmapper.hytale;

import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.EntityEventSystem;
import com.hypixel.hytale.component.system.WorldEventSystem;
import com.hypixel.hytale.server.core.event.events.ecs.BreakBlockEvent;
import com.hypixel.hytale.server.core.event.events.ecs.EnvironmentBreakBlockEvent;
import com.hypixel.hytale.server.core.event.events.ecs.PlaceBlockEvent;
import com.hypixel.hytale.server.core.event.events.ecs.UseBlockEvent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import halsmapper.core.geom.Pos;

import java.util.UUID;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import org.joml.Vector3i;

/**
 * Cache invalidation (design V1.0 §2.4): placed, broken and environment-broken blocks mark their section dirty and
 * their chunk's prefab hits stale. Changes these events miss (explosions, flowing fluid, other mods' block writes:
 * probe P6) are caught by the inventory's hash revalidation instead.
 */
final class BlockEvents {
    private BlockEvents() {}

    private static void changed(Mapper mapper, Store<EntityStore> store, Vector3i at) {
        if (at == null || mapper == null) return;
        String world = store.getExternalData().getWorld().getName();
        synchronized (mapper.lock) {
            WorldState s = mapper.world(world);
            if (s != null) s.changed(at.x, at.y, at.z);
        }
    }

    static final class Placed extends EntityEventSystem<EntityStore, PlaceBlockEvent> {
        private final Plugin plugin;

        Placed(Plugin plugin) {
            super(PlaceBlockEvent.class);
            this.plugin = plugin;
        }

        @Override
        public Query<EntityStore> getQuery() {
            return Query.any();
        }

        @Override
        public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store, CommandBuffer<EntityStore> buffer, PlaceBlockEvent e) {
            if (!e.isCancelled()) changed(plugin.mapper(), store, e.getTargetBlock());
        }
    }

    static final class Broken extends EntityEventSystem<EntityStore, BreakBlockEvent> {
        private final Plugin plugin;

        Broken(Plugin plugin) {
            super(BreakBlockEvent.class);
            this.plugin = plugin;
        }

        @Override
        public Query<EntityStore> getQuery() {
            return Query.any();
        }

        @Override
        public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store, CommandBuffer<EntityStore> buffer, BreakBlockEvent e) {
            if (e.isCancelled()) return;
            changed(plugin.mapper(), store, e.getTargetBlock());
            // A buried hunt chest is found by breaking the floor over it (V1.2 §2.2).
            Mapper m = plugin.mapper();
            Vector3i at = e.getTargetBlock();
            if (m != null && m.hunts != null && at != null) {
                m.hunts.blockBroken(store.getExternalData().getWorld(), new Pos(at.x, at.y, at.z), player(chunk, index));
            }
        }
    }

    static final class EnvironmentBroken extends WorldEventSystem<EntityStore, EnvironmentBreakBlockEvent> {
        private final Plugin plugin;

        EnvironmentBroken(Plugin plugin) {
            super(EnvironmentBreakBlockEvent.class);
            this.plugin = plugin;
        }

        @Override
        public void handle(Store<EntityStore> store, CommandBuffer<EntityStore> buffer, EnvironmentBreakBlockEvent e) {
            changed(plugin.mapper(), store, e.getTargetBlock());
        }
    }

    /** The player behind an event's entity, or null when it isn't a player. */
    static UUID player(ArchetypeChunk<EntityStore> chunk, int index) {
        PlayerRef p = chunk.getComponent(index, PlayerRef.getComponentType());
        return p == null ? null : p.getUuid();
    }

    /**
     * A block used: opening a chest is a "use" (there's no container-open event in 0.7.6), so hunts hear of it here
     * and check whether it was their chest.
     */
    static final class Used extends EntityEventSystem<EntityStore, UseBlockEvent.Post> {
        private final Plugin plugin;

        Used(Plugin plugin) {
            super(UseBlockEvent.Post.class);
            this.plugin = plugin;
        }

        @Override
        public Query<EntityStore> getQuery() {
            return Query.any();
        }

        @Override
        public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store, CommandBuffer<EntityStore> buffer, UseBlockEvent.Post e) {
            Mapper m = plugin.mapper();
            Vector3i at = e.getTargetBlock();
            if (m == null || m.hunts == null || at == null) return;
            World w = store.getExternalData().getWorld();
            m.hunts.containerOpened(w, new Pos(at.x, at.y, at.z), player(chunk, index));
        }
    }

    /** What the systems need from the plugin: the mapper once it's built (null before boot). */
    interface Plugin {
        Mapper mapper();
    }
}
