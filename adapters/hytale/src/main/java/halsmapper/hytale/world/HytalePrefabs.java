package halsmapper.hytale.world;

import com.hypixel.hytale.server.core.prefab.PrefabStore;
import com.hypixel.hytale.server.core.prefab.config.SelectionPrefabSerializer;
import com.hypixel.hytale.server.core.util.BsonUtil;
import com.hypixel.hytale.server.core.prefab.selection.standard.BlockSelection;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.prefab.Families;
import halsmapper.core.prefab.PrefabBlocks;
import halsmapper.core.prefab.PrefabCatalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The core's {@link PrefabCatalog} from the server's own world-generation prefabs (design V1.0 §3.6, decision 7:
 * signatures are built from the server's assets at start, never shipped). Reading prefab files is plain file work,
 * so it runs on a background thread; signature building afterwards is a sliced job.
 *
 * <p>Probe P7 (HM-005): the prefabs live in the asset pack ({@code Assets.zip}, {@code /Server/Prefabs}), reached by
 * {@code PrefabStore.getAssetPrefabsPath()} as a zip file system; {@code getWorldGenPrefabsPath()} doesn't exist. All
 * 9,282 read with {@code getPrefab(path)} in about 30 s. Placement only rotates (no mirrors). Spawner and editor
 * blocks differ per placement, so they're wildcards. Names are paths under the root without the file suffix.
 */
public final class HytalePrefabs {
    /** P7b: cells that come out differently per placement. */
    public static final Set<String> WILDCARDS = Set.of("Block_Spawner_Block", "Prefab_Spawner_Block", "Editor_Block");

    private HytalePrefabs() {}

    /** Prefab names to their files, in name order. Empty when the asset prefab folder can't be read. */
    public static TreeMap<String, Path> files(List<String> problems) {
        TreeMap<String, Path> out = new TreeMap<>();
        PrefabStore store = PrefabStore.get();
        Path root = store == null ? null : store.getAssetPrefabsPath();
        if (root == null || !Files.exists(root)) {
            problems.add("no asset prefab folder: prefab detection is off");
            return out;
        }
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(Files::isRegularFile).filter(p -> PrefabStore.isPrefabFileName(p.getFileName().toString())).forEach(p -> {
                String rel = root.relativize(p).toString().replace('\\', '/');
                out.put(PrefabStore.stripPrefabSuffix(rel), p);
            });
        } catch (IOException | RuntimeException e) {
            problems.add("couldn't list prefabs: " + e.getMessage());
        }
        return out;
    }

    /** Reads the enabled families' prefabs into a catalog. Unreadable prefabs are skipped and counted in problems. */
    public static PrefabCatalog read(TreeMap<String, Path> files, Families families, BlockTable blocks, List<String> problems) {
        PrefabCatalog c = new PrefabCatalog();
        PrefabStore store = PrefabStore.get();
        int failed = 0;
        for (var e : files.entrySet()) {
            String name = e.getKey();
            if (!families.enabled(name)) continue;
            BlockSelection sel;
            try {
                // Not store.getPrefab: PrefabStore keeps every prefab it reads in its own cache, and reading all of
                // them that way ran a 2 GB server out of heap (smoke run, 2026-11-10). Read and parse each file once.
                sel = SelectionPrefabSerializer.deserialize(BsonUtil.readDocumentNow(e.getValue()));
            } catch (RuntimeException ex) {
                sel = null;
            }
            if (sel == null) {
                failed++;
                continue;
            }
            PrefabBlocks pb = new PrefabBlocks(name);
            sel.forEachBlock((x, y, z, holder) -> {
                String key = blocks.get(holder.blockId()).key;
                if (!"?".equals(key)) pb.add(x, y, z, key, WILDCARDS.contains(key));
            });
            c.add(pb);
        }
        if (failed > 0) problems.add(failed + " prefab(s) couldn't be read");
        return c;
    }
}
