package halsmapper.hytale;

import halsmapper.core.json.Json;
import halsmapper.core.lang.Lang;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/** The jar's own data files: language files, block classes, network thresholds, prefab families, marker icons. */
public final class Resources {
    private Resources() {}

    /** A resource's text, or null when it isn't there. */
    public static String text(String path) {
        try (InputStream in = Resources.class.getClassLoader().getResourceAsStream(path)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * File names (not paths) in a resource folder, in name order. Works from the plugin jar and from a classes folder
     * (tests). The folder is found through a file known to be in it.
     */
    public static List<String> list(String folder, String knownFile) {
        List<String> out = new ArrayList<>();
        URL url = Resources.class.getClassLoader().getResource(folder + "/" + knownFile);
        if (url == null) return out;
        try {
            if ("jar".equals(url.getProtocol())) {
                JarURLConnection c = (JarURLConnection) url.openConnection();
                c.setUseCaches(false);
                try (JarFile jar = c.getJarFile()) {
                    Enumeration<JarEntry> e = jar.entries();
                    while (e.hasMoreElements()) {
                        String n = e.nextElement().getName();
                        if (n.startsWith(folder + "/") && n.indexOf('/', folder.length() + 1) < 0 && n.length() > folder.length() + 1) {
                            out.add(n.substring(folder.length() + 1));
                        }
                    }
                }
            } else if ("file".equals(url.getProtocol())) {
                Path dir = Path.of(url.toURI()).getParent();
                try (Stream<Path> s = Files.list(dir)) {
                    s.filter(Files::isRegularFile).forEach(p -> out.add(p.getFileName().toString()));
                }
            }
        } catch (IOException | URISyntaxException | RuntimeException e) {
            // Fall back to the one file we know.
            if (out.isEmpty()) out.add(knownFile);
        }
        out.sort(null);
        return out;
    }

    /** Every {@code halsmapper/lang/<lang>/*.json}, merged in name order; en-US under any other language. */
    public static Lang lang(String language, List<String> problems) {
        Lang l = new Lang(language);
        loadInto(l, "en-US", problems);
        if (!"en-US".equals(language)) loadInto(l, language, problems);
        return l;
    }

    private static void loadInto(Lang l, String language, List<String> problems) {
        String folder = "halsmapper/lang/" + language;
        for (String name : list(folder, "common.json")) {
            if (!name.endsWith(".json")) continue;
            String t = text(folder + "/" + name);
            if (t == null) continue;
            try {
                l.load(t);
            } catch (Json.ParseException e) {
                problems.add(folder + "/" + name + ": " + e.getMessage());
            }
        }
    }

    /** {@code markericons.json}: Hal's Mapper's icon names to the game's marker images. */
    public static Map<String, String> markerIcons() {
        Map<String, String> out = new LinkedHashMap<>();
        String t = text("halsmapper/hytale/markericons.json");
        if (t == null) return out;
        Map<String, Object> icons = Json.obj(Json.parseObject(t).get("icons"));
        if (icons == null) return out;
        for (Map.Entry<String, Object> e : icons.entrySet()) {
            if (e.getValue() instanceof String) out.put(e.getKey(), (String) e.getValue());
        }
        return out;
    }
}
