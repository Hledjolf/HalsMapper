package halsmapper.hytale;

import com.hypixel.hytale.server.spawning.assets.spawnmarker.config.SpawnMarker;
import halsmapper.core.find.EntitySource;
import halsmapper.core.geom.Pos;
import halsmapper.core.inventory.SpawnerRecord;
import halsmapper.hytale.bridge.ProsceniumBridge;
import halsmapper.hytale.world.HytaleEntities;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Camps by their spawn markers, for Proscenium (PRO-D037): on each landmark round, the creatures' markers within
 * {@link #REACH} of a player, in groups; each group once a session. Only when Proscenium is installed.
 */
final class Camps {
    static final int REACH = 64;
    /** Markers this close to one another are one camp. */
    static final int GROUP = 24;

    private final Mapper m;
    private final ProsceniumBridge bridge;
    private final Set<String> asked = new HashSet<>();

    private Camps(Mapper m, ProsceniumBridge bridge) {
        this.m = m;
        this.bridge = bridge;
    }

    static Camps open(Mapper m) {
        if (!Knowledge.loaded("Hledjolf:Proscenium")) return null;
        try {
            Generator g = m.generator;
            ProsceniumBridge b = ProsceniumBridge.open(s -> m.places.log.accept(s), new ProsceniumBridge.Reader() {
                public java.util.concurrent.CompletableFuture<List<halsmapper.core.placements.Placement>> near(String world, Pos at, int radius) {
                    return g.near(world, at, radius);
                }

                public Boolean covered(String world, int x, int z) {
                    return g.covered(world, x, z);
                }

                public Double integrity(String world, halsmapper.core.placements.Placement p) {
                    return g.integrity(world, p);
                }

                public java.util.Collection<halsmapper.core.placements.Placement> kept(String world) {
                    return g.kept(world);
                }

                public Map<String, Integer> unnamed(String world, Set<String> named) {
                    return g.unnamed(world, named);
                }

                public int changes(String world) {
                    return g.storeChanges(world);
                }

                public List<String> worlds() {
                    return g.worlds();
                }

                public String environment(String world, halsmapper.core.placements.Placement p) {
                    WorldState s;
                    synchronized (m.lock) {
                        s = m.world(world);
                    }
                    if (s == null) return null;
                    halsmapper.core.geom.Box b = p.bounds;
                    return s.chunks.environmentAt((b.minX + b.maxX) / 2, (b.minY + b.maxY) / 2, (b.minZ + b.maxZ) / 2);
                }

                public List<Map<String, Integer>> inhabitants(String world, List<halsmapper.core.placements.Placement> ps) {
                    WorldState s;
                    synchronized (m.lock) {
                        s = m.world(world);
                    }
                    List<Map<String, Integer>> out = new ArrayList<>();
                    if (s == null) {
                        for (int i = 0; i < ps.size(); i++) out.add(Map.of());
                        return out;
                    }
                    HytaleEntities entities = new HytaleEntities(s.world);
                    List<SpawnerRecord> markers = entities.spawnMarkers();
                    for (halsmapper.core.placements.Placement p : ps) out.add(inside(entities, markers, p));
                    return out;
                }

                public List<halsmapper.core.placements.Placement> group(String world, halsmapper.core.placements.Placement p) {
                    return g.group(world, p);
                }

                public List<halsmapper.core.placements.Placement> regrouped(String world) {
                    return g.regrouped(world);
                }
            });
            if (b == null) return null;
            g.listen(b::answered);
            for (String w : g.worlds()) b.answered(w, new ArrayList<>(g.kept(w)));
            return new Camps(m, b);
        } catch (LinkageError e) {
            m.warn("Proscenium is installed but its api doesn't match (" + e + "): camps aren't registered");
            return null;
        }
    }

    void askAround(String world, Pos at, int radius, int max) {
        bridge.askAround(world, at.x, at.y, at.z, radius, max);
    }

    String summary() {
        return bridge.summary();
    }

    int pending() {
        return bridge.pending();
    }

    /** On the world's thread. */
    void round(WorldState s, List<Pos> players) {
        bridge.poll(s.name);
        if (players.isEmpty()) return;
        HytaleEntities entities = new HytaleEntities(s.world);
        List<SpawnerRecord> near = new ArrayList<>();
        long r2 = (long) REACH * REACH;
        for (SpawnerRecord r : entities.spawnMarkers()) {
            for (Pos p : players) {
                long dx = r.pos.x - p.x, dz = r.pos.z - p.z;
                if (dx * dx + dz * dz <= r2) {
                    near.add(r);
                    break;
                }
            }
        }
        for (List<SpawnerRecord> g : groups(near)) {
            long x = 0, y = 0, z = 0;
            for (SpawnerRecord r : g) {
                x += r.pos.x;
                y += r.pos.y;
                z += r.pos.z;
            }
            Pos c = new Pos((int) (x / g.size()), (int) (y / g.size()), (int) (z / g.size()));
            String key = s.name + ":" + Math.floorDiv(c.x, 16) + ":" + Math.floorDiv(c.z, 16);
            if (!asked.add(key)) continue;
            bridge.ask(new ProsceniumBridge.Group(s.name, c.x, c.y, c.z, inhabitants(entities, g, c)));
        }
    }

    /** What's alive around a group, by marker type: creatures whose role a marker there spawns. Empty when none. */
    private static Map<String, Integer> inhabitants(HytaleEntities entities, List<SpawnerRecord> g, Pos c) {
        return inhabitants(entities, g, c, GROUP + 8);
    }

    private static Map<String, Integer> inhabitants(HytaleEntities entities, List<SpawnerRecord> g, Pos c, int radius) {
        Map<String, Set<String>> roles = new TreeMap<>();
        for (SpawnerRecord r : g) {
            Set<String> rs = roles.computeIfAbsent(r.id, k -> new HashSet<>());
            SpawnMarker mk = SpawnMarker.getAssetMap().getAsset(r.id);
            if (mk != null && mk.getWeightedConfigurations() != null) mk.getWeightedConfigurations().forEach(w -> {
                if (w.getNpc() != null) rs.add(w.getNpc());
            });
        }
        Map<String, Integer> out = new TreeMap<>();
        for (EntitySource.Sighting seen : entities.mobs(c, radius)) {
            for (Map.Entry<String, Set<String>> e : roles.entrySet()) {
                if (e.getValue().contains(seen.role)) {
                    out.merge(e.getKey(), 1, Integer::sum);
                    break;
                }
            }
        }
        return out;
    }

    /** What's alive in a building's own box (4 blocks of give), by the type of the markers standing in it (PRO-D064). */
    static Map<String, Integer> inside(HytaleEntities entities, List<SpawnerRecord> markers, halsmapper.core.placements.Placement p) {
        List<SpawnerRecord> in = new ArrayList<>();
        for (SpawnerRecord r : markers) if (p.holds(r.pos.x, r.pos.y, r.pos.z, 4)) in.add(r);
        if (in.isEmpty()) return Map.of();
        halsmapper.core.geom.Box b = p.bounds;
        Pos c = new Pos((b.minX + b.maxX) / 2, (b.minY + b.maxY) / 2, (b.minZ + b.maxZ) / 2);
        int r = Math.max(b.maxX - b.minX, Math.max(b.maxY - b.minY, b.maxZ - b.minZ)) / 2 + 6;
        return inhabitants(entities, in, c, r);
    }

    /** Single-link groups: a marker within {@link #GROUP} blocks of any in a group joins it. */
    static List<List<SpawnerRecord>> groups(List<SpawnerRecord> markers) {
        List<List<SpawnerRecord>> out = new ArrayList<>();
        boolean[] used = new boolean[markers.size()];
        long g2 = (long) GROUP * GROUP;
        for (int i = 0; i < markers.size(); i++) {
            if (used[i]) continue;
            List<SpawnerRecord> g = new ArrayList<>();
            g.add(markers.get(i));
            used[i] = true;
            for (int k = 0; k < g.size(); k++) {
                for (int j = 0; j < markers.size(); j++) {
                    if (!used[j] && g.get(k).pos.dist2(markers.get(j).pos) <= g2) {
                        used[j] = true;
                        g.add(markers.get(j));
                    }
                }
            }
            out.add(g);
        }
        return out;
    }
}
