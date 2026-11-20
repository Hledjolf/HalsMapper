package halsmapper.hytale;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.json.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Operator settings, {@code config.json} in the plugin's data folder (design README §7; all Op Only). Missing keys
 * keep their defaults; bad values are reported and keep their defaults. The file is written back with every key, so
 * operators see what they can change.
 */
public final class Settings {
    /** Inventory cache cap per world, in megabytes. */
    public int cacheMegabytes = 64;
    /**
     * Survey build records held in memory per world, in megabytes (estimated). Unchanged regions over it are dropped
     * and read again when needed. 64 MB holds about 1,600 packed records (about 40 KB each with heights and
     * surface): six full 16 x 16 regions, enough for a default search's 2 x 2 regions plus the background survey's.
     */
    public int surveyCacheMegabytes = 64;
    /** Creative-mode players may use these (README §7: each one can be switched off). */
    public boolean creativeFind = true;
    public boolean creativeDescribe = true;
    public boolean creativeChanges = true;
    public boolean creativeMarkers = true;
    /** Buried ores for Creative players (operators always see them). */
    public boolean creativeBuriedOres = false;
    /** Detect New Construction drops cells whose old and new classes are both on this list. */
    public final List<String> dncIgnore = new ArrayList<>(List.of("plant", "leaves", "crop", "fluid", "snow", "fire"));
    public int dncRadius = 2;
    public int maxRadiusChunks = 8;
    public int markersPerPlayer = 100;
    public int markersPerMod = 500;
    /** Mod markers are accepted but never drawn. */
    public boolean modMarkersOff = false;
    /** The background survey (V1.1 §2.9): on, and how far around players, anchors and spawn it reaches, in chunks. */
    public boolean survey = true;
    public int surveyPlayerRadius = 8;
    public int surveyAnchorRadius = 8;
    public int surveyCapRadius = 64;
    /** Survey chunks nobody has loaded from the world generator (§2.9.4). */
    public boolean surveyGeneratorCopies = true;
    /**
     * The largest area (blocks from the centre) one stitched graph covers for a search, a route or a hunt. A
     * stitched area's working memory grows with its size; 96 blocks is about 7 x 7 chunks.
     */
    public int surveySearchRadius = 128; // 2026-11-17: Medium reaches 128 (QG-D087); 81 chunks ran fine on 2 GB (HM-019)
    /** {@code offsetPin} until probe P4 says the map can draw circles. */
    public String vagueMarkers = "offsetPin";
    /** The default directions style (1.2). */
    public String directionsStyle = "detailed";

    /** Reads a config file's text; returns problems for people, empty when all was well. */
    public List<String> load(String text) {
        List<String> problems = new ArrayList<>();
        if (text == null) return problems;
        Map<String, Object> m;
        try {
            m = Json.parseObject(text);
        } catch (Json.ParseException e) {
            problems.add("config.json isn't valid JSON (" + e.getMessage() + "); using defaults");
            return problems;
        }
        cacheMegabytes = whole(m, "cacheMegabytes", cacheMegabytes, 1, 4096, problems);
        surveyCacheMegabytes = whole(m, "surveyCacheMegabytes", surveyCacheMegabytes, 8, 4096, problems);
        creativeFind = bool(m, "creativeFind", creativeFind, problems);
        creativeDescribe = bool(m, "creativeDescribe", creativeDescribe, problems);
        creativeChanges = bool(m, "creativeChanges", creativeChanges, problems);
        creativeMarkers = bool(m, "creativeMarkers", creativeMarkers, problems);
        creativeBuriedOres = bool(m, "creativeBuriedOres", creativeBuriedOres, problems);
        dncRadius = whole(m, "dncRadius", dncRadius, 0, 8, problems);
        maxRadiusChunks = whole(m, "maxRadiusChunks", maxRadiusChunks, 1, 16, problems);
        markersPerPlayer = whole(m, "markersPerPlayer", markersPerPlayer, 0, 10000, problems);
        markersPerMod = whole(m, "markersPerMod", markersPerMod, 0, 100000, problems);
        modMarkersOff = bool(m, "modMarkersOff", modMarkersOff, problems);
        survey = bool(m, "survey", survey, problems);
        surveyPlayerRadius = whole(m, "surveyPlayerRadius", surveyPlayerRadius, 0, 32, problems);
        surveyAnchorRadius = whole(m, "surveyAnchorRadius", surveyAnchorRadius, 0, 32, problems);
        surveyCapRadius = whole(m, "surveyCapRadius", surveyCapRadius, 0, 256, problems);
        surveyGeneratorCopies = bool(m, "surveyGeneratorCopies", surveyGeneratorCopies, problems);
        surveySearchRadius = whole(m, "surveySearchRadius", surveySearchRadius, 32, 512, problems);
        if (m.containsKey("vagueMarkers")) {
            Object v = m.get("vagueMarkers");
            if ("offsetPin".equals(v) || "circle".equals(v)) {
                vagueMarkers = (String) v;
            } else {
                problems.add("vagueMarkers must be offsetPin or circle");
            }
        }
        if (m.containsKey("directionsStyle")) {
            Object v = m.get("directionsStyle");
            if ("detailed".equals(v) || "terse".equals(v) || "riddle".equals(v)) {
                directionsStyle = (String) v;
            } else {
                problems.add("directionsStyle must be detailed, terse or riddle");
            }
        }
        List<Object> ignore = Json.arr(m.get("dncIgnore"));
        if (ignore != null) {
            dncIgnore.clear();
            for (Object o : ignore) {
                if (o instanceof String && BlockClass.byId((String) o) != null) {
                    dncIgnore.add((String) o);
                } else {
                    problems.add("dncIgnore: unknown block class " + o);
                }
            }
        }
        return problems;
    }

    private static int whole(Map<String, Object> m, String key, int dflt, int min, int max, List<String> problems) {
        if (!m.containsKey(key)) return dflt;
        Object v = m.get(key);
        if (v instanceof Long && (Long) v >= min && (Long) v <= max) return (int) (long) (Long) v;
        problems.add(key + " must be a whole number from " + min + " to " + max);
        return dflt;
    }

    private static boolean bool(Map<String, Object> m, String key, boolean dflt, List<String> problems) {
        if (!m.containsKey(key)) return dflt;
        Object v = m.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        problems.add(key + " must be true or false");
        return dflt;
    }

    /** Every setting, for writing the file back. */
    public String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cacheMegabytes", (long) cacheMegabytes);
        m.put("surveyCacheMegabytes", (long) surveyCacheMegabytes);
        m.put("creativeFind", creativeFind);
        m.put("creativeDescribe", creativeDescribe);
        m.put("creativeChanges", creativeChanges);
        m.put("creativeMarkers", creativeMarkers);
        m.put("creativeBuriedOres", creativeBuriedOres);
        m.put("dncIgnore", new ArrayList<Object>(dncIgnore));
        m.put("dncRadius", (long) dncRadius);
        m.put("maxRadiusChunks", (long) maxRadiusChunks);
        m.put("markersPerPlayer", (long) markersPerPlayer);
        m.put("markersPerMod", (long) markersPerMod);
        m.put("modMarkersOff", modMarkersOff);
        m.put("survey", survey);
        m.put("surveyPlayerRadius", (long) surveyPlayerRadius);
        m.put("surveyAnchorRadius", (long) surveyAnchorRadius);
        m.put("surveyCapRadius", (long) surveyCapRadius);
        m.put("surveyGeneratorCopies", surveyGeneratorCopies);
        m.put("surveySearchRadius", (long) surveySearchRadius);
        m.put("vagueMarkers", vagueMarkers);
        m.put("directionsStyle", directionsStyle);
        return Json.pretty(m);
    }
}
