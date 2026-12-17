package halsmapper.hytale;

import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.PluginBase;
import com.hypixel.hytale.server.core.plugin.PluginManager;
import halsmapper.core.describe.DescriberData;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Other mods' additions to the describer's lists, read from their jars at start: {@code halsmapper/eyecatch/*.json} (what
 * catches the eye, V1.1 section 4.1) and {@code halsmapper/materials/*.json} (what floors and walls are called). In jar
 * name order, then file name order. A file that isn't right is left out whole, with a warning.
 */
final class Sidecars {
    private static final String EYECATCH = "halsmapper/eyecatch/";
    private static final String MATERIALS = "halsmapper/materials/";
    /** Named places (V1.1 section 2.9.7), at the jar's root as the design has it. */
    private static final String LANDMARKS = "halsmapper.landmarks.json";

    private Sidecars() {}

    static void read(DescriberData data, halsmapper.core.landmarks.Candidates.Rules landmarks, Consumer<String> info, Consumer<String> warn) {
        List<Path> jars = new ArrayList<>();
        for (PluginBase p : PluginManager.get().getPlugins()) {
            Path f = p instanceof JavaPlugin ? ((JavaPlugin) p).getFile() : null;
            if (f != null && f.toString().endsWith(".jar") && Files.isRegularFile(f) && !jars.contains(f)) jars.add(f);
        }
        Collections.sort(jars);
        int before = landmarks.problems.size();
        for (Path f : jars) {
            try (JarFile jar = new JarFile(f.toFile())) {
                List<String> names = new ArrayList<>();
                jar.stream().map(JarEntry::getName).filter(n -> n.endsWith(".json") && (n.startsWith(EYECATCH) || n.startsWith(MATERIALS) || n.equals(LANDMARKS)))
                    .forEach(names::add);
                Collections.sort(names);
                for (String n : names) {
                    try (InputStream in = jar.getInputStream(jar.getEntry(n))) {
                        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        if (n.equals(LANDMARKS)) {
                            landmarks.load(text, f.getFileName() + "/" + n);
                            continue;
                        }
                        if (n.startsWith(EYECATCH)) data.eyecatch.load(text);
                        else data.materials.load(text);
                        info.accept("read " + n + " from " + f.getFileName());
                    } catch (RuntimeException e) {
                        warn.accept(f.getFileName() + ", " + n + " is left out: " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                warn.accept("couldn't look for descriptions in " + f.getFileName() + ": " + e.getMessage());
            }
        }
        for (String p : landmarks.problems.subList(before, landmarks.problems.size())) warn.accept("landmarks: " + p);
    }
}
