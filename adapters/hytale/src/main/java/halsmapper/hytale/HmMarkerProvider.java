package halsmapper.hytale;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.vector.Transform;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.universe.world.worldmap.WorldMapManager;
import com.hypixel.hytale.server.core.universe.world.worldmap.markers.MapMarkerBuilder;
import com.hypixel.hytale.server.core.universe.world.worldmap.markers.MarkersCollector;
import halsmapper.core.markers.Marker;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Hal's Mapper's markers on Hytale's own map (design V1.0 §4.3): one provider per world, asked per player on each
 * map update, giving that player the markers the book says they may see. Vague markers are drawn at their offset
 * pin ({@code drawX}, {@code drawZ}); the true spot never reaches the client.
 *
 * <p><b>Threads</b> (V1.0 §4.3): the game calls {@link #update} on its WorldMap thread, where the entity store may
 * not be touched (it throws, and the exception ends the map thread for the session: playtest 2026-11-11, blank
 * map). So {@link #refresh} runs on the world's own thread and publishes an immutable snapshot keyed by each
 * player's {@code Player} component (by identity, looked up there); {@code update} reads only that snapshot, never
 * the player, and catches everything.
 */
final class HmMarkerProvider implements WorldMapManager.MarkerProvider {
    static final String KEY = "halsmapper";

    /** One marker as drawn, built on the world thread. */
    record Drawn(String id, String image, double x, double y, double z, String label) {}

    private final Mapper mapper;
    private final Consumer<String> warn;
    private volatile Map<Player, List<Drawn>> snapshot = Collections.emptyMap();
    private volatile boolean warned;

    HmMarkerProvider(Mapper mapper, Consumer<String> warn) {
        this.mapper = mapper;
        this.warn = warn;
    }

    /** World thread only: rebuilds the snapshot for the players in {@code world}. */
    void refresh(World world) {
        Map<Player, List<Drawn>> next = new IdentityHashMap<>();
        Store<EntityStore> store = world.getEntityStore().getStore();
        for (PlayerRef p : world.getPlayerRefs()) {
            UUID id = p.getUuid();
            Ref<EntityStore> r = p.getReference();
            if (id == null || r == null) continue;
            Player player = store.getComponent(r, Player.getComponentType());
            if (player == null) continue;
            boolean op = Permissions.isOperator(id);
            List<Marker> markers;
            synchronized (mapper.lock) {
                markers = mapper.book.drawFor(world.getName(), id.toString(), op);
            }
            List<Drawn> drawn = new ArrayList<>(markers.size());
            for (Marker m : markers) {
                String image = mapper.icons.getOrDefault(m.icon, mapper.icons.getOrDefault("poi", "Coordinate.png"));
                drawn.add(new Drawn(m.id, image, m.drawX + 0.5, m.pos.y, m.drawZ + 0.5, m.label));
            }
            next.put(player, List.copyOf(drawn));
        }
        snapshot = Collections.unmodifiableMap(next);
    }

    /** Any thread (the game's WorldMap thread): reads the snapshot only. Never throws. */
    @Override
    public void update(World world, Player player, MarkersCollector out) {
        try {
            if (player == null) return;
            List<Drawn> list = snapshot.get(player);
            if (list == null) return;
            for (Drawn d : list) {
                out.add(new MapMarkerBuilder(d.id(), d.image(), new Transform(d.x(), d.y(), d.z()))
                        .withCustomName(d.label()).build());
            }
        } catch (Throwable e) {
            if (!warned) {
                warned = true;
                warn.accept("map markers skipped after an error (logged once): " + e);
            }
        }
    }

    /** For the self-test: adds (or with null, drops) one player's entry in the snapshot. */
    void seed(Player player, List<Drawn> markers) {
        Map<Player, List<Drawn>> next = new IdentityHashMap<>(snapshot);
        if (markers == null) next.remove(player);
        else next.put(player, List.copyOf(markers));
        snapshot = Collections.unmodifiableMap(next);
    }

    /** For the self-test: whether {@link #update} has caught an error. */
    boolean hasWarned() {
        return warned;
    }

    /** For the self-test: how many players the snapshot holds. */
    int snapshotSize() {
        return snapshot.size();
    }
}
