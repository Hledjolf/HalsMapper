package halsmapper.core.describe;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.find.Names;
import halsmapper.core.json.Json;

import java.util.Map;

/** What floors and walls are made of, in words ({@code materials.json}, V1.1 §4.3.3). Later files add or replace. */
public final class Materials {
    private static final String[] SHAPES = {" pillar", " roof", " stairs", " half", " beam", " wall", " fence", " platform"};

    private final Globs<String> names = new Globs<>();

    public Materials load(String jsonText) {
        Map<String, Object> m = Json.parseObject(jsonText);
        for (String k : m.keySet()) {
            if (!k.equals("schema") && !k.equals("about") && !k.equals("materials")) throw new Json.ParseException("unknown materials setting " + k);
        }
        Map<String, Object> list = Json.obj(m.get("materials"));
        if (list == null) throw new Json.ParseException("materials.json has no materials");
        for (Map.Entry<String, Object> e : list.entrySet()) {
            if (!(e.getValue() instanceof String)) throw new Json.ParseException("material " + e.getKey() + " is not text");
        }
        for (Map.Entry<String, Object> e : list.entrySet()) names.put(e.getKey(), (String) e.getValue());
        return this;
    }

    /** "mossy stone"; empty when the block is never said as a surface. */
    public String name(BlockTable blocks, String key) {
        String n = names.get(key);
        if (n != null) return n;
        n = Names.spoken(blocks, key);
        for (String s : SHAPES) if (n.endsWith(s)) return n.substring(0, n.length() - s.length());
        return n;
    }
}
