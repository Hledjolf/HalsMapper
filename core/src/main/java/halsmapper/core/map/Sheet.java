package halsmapper.core.map;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One map sheet as data (design V1.3 §1–§3): a square grid of {@link Terrain} cells, top-down (north up, so grid
 * row 0 is the sheet's northern edge), with {@link Symbol} marks and labels over it. A cell covers
 * {@link #scale} × {@link #scale} block columns; cell (gx, gz) starts at world column (x0 + gx·scale,
 * z0 + gz·scale).
 */
public final class Sheet {
    /** A mark on a cell, with an optional label (already in words, or the language key when no language was given). */
    public static final class Mark {
        public final int gx;
        public final int gz;
        public final Symbol symbol;
        public final String label;

        public Mark(int gx, int gz, Symbol symbol, String label) {
            this.gx = gx;
            this.gz = gz;
            this.symbol = symbol;
            this.label = label;
        }

        @Override
        public String toString() {
            return symbol.id() + "@" + gx + "," + gz + (label == null ? "" : " '" + label + "'");
        }
    }

    /** 1-based, in reading order. */
    public final int number;
    /** The overworld sheet (sheet 1 when the route starts above ground). */
    public final boolean overworld;
    public final int size;
    public final int scale;
    public final int x0;
    public final int z0;
    /** The band's walk levels (lowest and highest y the route has on this sheet). */
    public int minY;
    public int maxY;
    /** The route's walk points on this sheet, as indexes into the whole walk: [from, to). */
    public int walkFrom;
    public int walkTo;
    public String title;
    private final Terrain[] cells;
    public final List<Mark> marks = new ArrayList<>();

    public Sheet(int number, boolean overworld, int size, int scale, int x0, int z0) {
        this.number = number;
        this.overworld = overworld;
        this.size = size;
        this.scale = scale;
        this.x0 = x0;
        this.z0 = z0;
        this.cells = new Terrain[size * size];
        Arrays.fill(cells, Terrain.BLANK);
    }

    public Terrain cell(int gx, int gz) {
        return cells[gz * size + gx];
    }

    public void set(int gx, int gz, Terrain t) {
        cells[gz * size + gx] = t;
    }

    public boolean inside(int gx, int gz) {
        return gx >= 0 && gz >= 0 && gx < size && gz < size;
    }

    /** The grid cell holding a world column; may be outside the grid. */
    public int gx(int x) {
        return Math.floorDiv(x - x0, scale);
    }

    public int gz(int z) {
        return Math.floorDiv(z - z0, scale);
    }

    /** The centre block of a cell. */
    public Pos centre(int gx, int gz, int y) {
        return new Pos(x0 + gx * scale + scale / 2, y, z0 + gz * scale + scale / 2);
    }

    /** Marks at a cell, in the order they were added. */
    public List<Mark> marksAt(int gx, int gz) {
        List<Mark> out = new ArrayList<>();
        for (Mark m : marks) {
            if (m.gx == gx && m.gz == gz) out.add(m);
        }
        return out;
    }

    public int count(Symbol s) {
        int n = 0;
        for (Mark m : marks) {
            if (m.symbol == s) n++;
        }
        return n;
    }

    public int count(Terrain t) {
        int n = 0;
        for (Terrain c : cells) {
            if (c == t) n++;
        }
        return n;
    }

    /**
     * The text map (design V1.3 §4, renderer 2): one line per grid row, the terrain's character with the topmost
     * mark's character over it. A FADED route cell shows only its terrain.
     */
    public String text() {
        char[][] g = new char[size][size];
        for (int z = 0; z < size; z++) {
            for (int x = 0; x < size; x++) g[z][x] = cell(x, z).ch;
        }
        for (Mark m : marks) {
            if (m.symbol.ch != '\0' && inside(m.gx, m.gz)) g[m.gz][m.gx] = m.symbol.ch;
        }
        StringBuilder b = new StringBuilder();
        for (int z = 0; z < size; z++) {
            int end = size;
            while (end > 0 && g[z][end - 1] == ' ') end--;
            b.append(g[z], 0, end).append('\n');
        }
        return b.toString();
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("number", (long) number);
        m.put("overworld", overworld);
        m.put("title", title);
        m.put("size", (long) size);
        m.put("scale", (long) scale);
        m.put("x0", (long) x0);
        m.put("z0", (long) z0);
        m.put("minY", (long) minY);
        m.put("maxY", (long) maxY);
        List<Object> rows = new ArrayList<>();
        for (int z = 0; z < size; z++) {
            StringBuilder r = new StringBuilder();
            for (int x = 0; x < size; x++) r.append(cell(x, z).ch);
            rows.add(r.toString());
        }
        m.put("cells", rows);
        List<Object> ms = new ArrayList<>();
        for (Mark k : marks) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("x", (long) k.gx);
            o.put("z", (long) k.gz);
            o.put("symbol", k.symbol.id());
            if (k.label != null) o.put("label", k.label);
            ms.add(o);
        }
        m.put("marks", ms);
        return m;
    }
}
