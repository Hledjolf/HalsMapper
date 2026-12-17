package halsmapper.hytale.world;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.spatial.SpatialResource;
import com.hypixel.hytale.server.core.modules.entity.EntityModule;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.spawning.spawnmarkers.SpawnMarkerEntity;
import halsmapper.core.find.EntitySource;
import halsmapper.core.geom.Pos;
import halsmapper.core.inventory.SpawnerRecord;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.List;

/**
 * The core's {@link EntitySource}: live NPCs near a point, from the world's entity spatial structure, with their
 * role names; and the world's live spawn markers for the SpawnerFinder. Must be called on the world's thread.
 *
 * <p>Probe P5 (HM-005): spawn markers are {@code SpawnMarkerEntity} components in the entity store, positioned by
 * {@code TransformComponent}; they exist only in chunks a player has made active (a headless world with no players
 * has none). Block spawners and prefab spawners are components in the chunk store with no position the probe could
 * read, so the SpawnerFinder lists spawn markers only; spawner blocks are found as blocks by key
 * ({@code Block_Spawner_Block}, {@code Prefab_Spawner_Block}) with the stone finder.
 */
public final class HytaleEntities implements EntitySource {
    private final World world;

    public HytaleEntities(World world) {
        this.world = world;
    }

    private static Pos floor(Vector3d p) {
        return new Pos((int) Math.floor(p.x), (int) Math.floor(p.y), (int) Math.floor(p.z));
    }

    @Override
    public List<Sighting> mobs(Pos centre, int radius) {
        List<Sighting> out = new ArrayList<>();
        Store<EntityStore> store = world.getEntityStore().getStore();
        SpatialResource<Ref<EntityStore>, EntityStore> spatial = store.getResource(EntityModule.get().getEntitySpatialResourceType());
        if (spatial == null) return out;
        List<Ref<EntityStore>> refs = new ArrayList<>();
        spatial.getSpatialStructure().collect(new Vector3d(centre.x + 0.5, centre.y + 0.5, centre.z + 0.5), radius, refs);
        for (Ref<EntityStore> ref : refs) {
            NPCComponent npc = store.getComponent(ref, NPCComponent.getComponentType());
            if (npc == null) continue;
            TransformComponent t = store.getComponent(ref, TransformComponent.getComponentType());
            if (t == null || t.getPosition() == null) continue;
            // NPC roles carry no family in 0.7.6 that the probes found: the role name stands alone.
            out.add(new Sighting(npc.getRoleName(), null, floor(t.getPosition())));
        }
        return out;
    }

    /** Every live spawn marker in the world (P5), as spawner records; positions from the transform. */
    public List<SpawnerRecord> spawnMarkers() {
        List<SpawnerRecord> out = new ArrayList<>();
        Store<EntityStore> es = world.getEntityStore().getStore();
        es.forEachChunk(SpawnMarkerEntity.getComponentType(), (chunk, buffer) -> {
            for (int i = 0; i < chunk.size(); i++) {
                SpawnMarkerEntity m = chunk.getComponent(i, SpawnMarkerEntity.getComponentType());
                if (m == null) continue;
                TransformComponent t = chunk.getComponent(i, TransformComponent.getComponentType());
                Vector3d p = t != null && t.getPosition() != null ? t.getPosition() : m.getSpawnPosition();
                if (p == null) continue;
                SpawnerRecord r = new SpawnerRecord(SpawnerRecord.Kind.SPAWN_MARKER, m.getSpawnMarkerId(), floor(p), m.getSpawnMarkerId(), -1);
                java.util.Set<java.util.UUID> by = m.getSuppressedBy();
                r.suppressed = by != null && !by.isEmpty();
                out.add(r);
            }
        });
        return out;
    }
}
