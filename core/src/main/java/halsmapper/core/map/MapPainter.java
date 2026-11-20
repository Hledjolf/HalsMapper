package halsmapper.core.map;

/**
 * Draws a {@link Sheet} as pixels (design V1.3 §4, renderer 3): a parchment palette, each cell
 * {@code cellPixels} square, the route as dots, symbols as small pixel glyphs, a frame round the edge. The
 * {@code sketch} look leaves rock blank (parchment); {@code dark} shades it.
 */
public final class MapPainter {
    private MapPainter() {}

    public static final class Options {
        public int cellPixels = 8;
        /** {@code sketch} or {@code dark}. */
        public String look = "sketch";
        public int frame = 3;
    }

    static final int PARCHMENT = 0xE9D6AA;
    static final int INK = 0x4A3524;
    static final int ROUTE = 0x96281E;

    static int colour(Terrain t, boolean dark) {
        switch (t) {
            case ROCK: return dark ? 0x5C4E3E : PARCHMENT;
            case FLOOR: return 0xFAF0D2;
            case WATER: return 0x6E96BE;
            case LAVA: return 0xD25A28;
            case GRASS: return 0xBECD8C;
            case TREES: return 0x6E965A;
            case SAND: return 0xEBD796;
            case STONE: return 0xAAA596;
            case SNOW: return 0xF5F5F5;
            default: return PARCHMENT;
        }
    }

    /** 5x5 glyphs, rows top to bottom, '#' = ink. */
    static String glyph(Symbol s) {
        switch (s) {
            case TREASURE: return "#...#.#.#...#...#.#.#...#";
            case ENTRANCE: return ".###.#...##...##...##...#";
            case DOWN: return "..#....#..#.#.#.###...#..";
            case UP: return "..#...###.#.#.#..#....#..";
            case LINK_IN: return ".###.#...##...##...#.###.";
            case START: return ".###.###############.###.";
            case POOL: return ".....##.#.#.##.....##.#.#";
            case ORE: return "..#...###.#####.###...#..";
            case LIGHT: return "#.#.#.###.#####.###.#.#.#";
            case CLUTTER: return "##.##.....##.##.....##.##";
            case LANDMARK: return "..#....#...###..###.#####";
            default: return null;
        }
    }

    static int symbolColour(Symbol s) {
        switch (s) {
            case TREASURE: return 0xC81E1E;
            case POOL: return 0x285A96;
            case ORE: return 0x7A4A8C;
            case LIGHT: return 0xC8961E;
            default: return INK;
        }
    }

    /** The sheet's pixels: width = height = size × cellPixels + 2 × frame. 3 bytes per pixel. */
    public static byte[] rgb(Sheet sh, Options o) {
        int c = o.cellPixels, w = sh.size * c + 2 * o.frame;
        byte[] px = new byte[w * w * 3];
        boolean dark = "dark".equals(o.look);
        fill(px, w, 0, 0, w, w, INK);
        for (int gz = 0; gz < sh.size; gz++) {
            for (int gx = 0; gx < sh.size; gx++) {
                fill(px, w, o.frame + gx * c, o.frame + gz * c, c, c, colour(sh.cell(gx, gz), dark));
            }
        }
        int dot = Math.max(2, c / 3);
        for (Sheet.Mark m : sh.marks) {
            if (!m.symbol.isLine() || !sh.inside(m.gx, m.gz)) continue;
            fill(px, w, o.frame + m.gx * c + (c - dot) / 2, o.frame + m.gz * c + (c - dot) / 2, dot, dot, ROUTE);
        }
        for (Sheet.Mark m : sh.marks) {
            String g = glyph(m.symbol);
            if (g == null || !sh.inside(m.gx, m.gz)) continue;
            int unit = Math.max(1, c / 5);
            int gsize = unit * 5;
            int ox = o.frame + m.gx * c + (c - gsize) / 2, oz = o.frame + m.gz * c + (c - gsize) / 2;
            for (int r = 0; r < 5; r++) {
                for (int k = 0; k < 5; k++) {
                    if (g.charAt(r * 5 + k) == '#') fill(px, w, ox + k * unit, oz + r * unit, unit, unit, symbolColour(m.symbol));
                }
            }
        }
        return px;
    }

    public static int width(Sheet sh, Options o) {
        return sh.size * o.cellPixels + 2 * o.frame;
    }

    /** The sheet as PNG bytes. */
    public static byte[] png(Sheet sh, Options o) {
        int w = width(sh, o);
        return Png.encodeRgb(w, w, rgb(sh, o));
    }

    static void fill(byte[] px, int w, int x, int y, int fw, int fh, int rgb) {
        for (int yy = Math.max(0, y); yy < Math.min(w, y + fh); yy++) {
            for (int xx = Math.max(0, x); xx < Math.min(w, x + fw); xx++) {
                int i = (yy * w + xx) * 3;
                px[i] = (byte) (rgb >>> 16);
                px[i + 1] = (byte) (rgb >>> 8);
                px[i + 2] = (byte) rgb;
            }
        }
    }
}
