package halsmapper.core.dnc;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.text.Words;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One sentence per cluster (V1.0 §6.4), from {@code lang/<lang>/dnc.json}, relative to the player. Only
 * changes: it never names a removed block (dug clusters carry no block names at all) and never says what
 * used to be there. Block names are the game's display names, lower-cased mid-sentence.
 */
public final class ChangeDescriber {
    private final Lang lang;
    private final BlockTable blocks;
    private final NameTable fluids;

    public ChangeDescriber(Lang lang, BlockTable blocks, NameTable fluids) {
        this.lang = lang;
        this.blocks = blocks;
        this.fluids = fluids;
    }

    public String describe(Cluster c, Pos player) {
        Box b = c.box;
        int sx = b.sizeX(), sy = b.sizeY(), sz = b.sizeZ();
        int w = Math.max(sx, sz), d = Math.min(sx, sz);
        // The level is measured to the nearest part of the cluster: a hut standing on the player's ground is
        // "at your level" though its middle is above the player's feet.
        int y = Math.max(b.minY, Math.min(b.maxY, player.y));
        String where = Words.where(lang, player, new Pos(c.centroid.x, y, c.centroid.z));
        switch (c.shape) {
            case STRUCTURE:
                return lang.get("dnc.structure", "blocks", names(c), "w", w, "d", d, "h", sy, "where", where);
            case WALL:
                return lang.get("dnc.wall", "blocks", names(c), "len", w, "h", sy, "where", where);
            case FLOOR:
                return lang.get("dnc.floor", "blocks", names(c), "w", w, "d", d, "where", where);
            case ROOF:
                return lang.get("dnc.roof", "blocks", names(c), "w", w, "d", d, "where", where);
            case PILLAR:
                return lang.get("dnc.pillar", "blocks", names(c), "h", sy, "where", where);
            case TUNNEL:
                return tunnel(c, player);
            case CLEARING:
                return lang.get("dnc.clearing", "w", w, "d", d, "where", where);
            case EXCAVATION:
                return lang.get("dnc.excavation", "w", w, "d", d, "h", sy, "where", where);
            case PIT:
                return lang.get("dnc.pit", "w", w, "d", d, "h", sy, "where", where);
            case ROOM:
                return lang.get("dnc.room", "w", w, "d", d, "h", sy, "where", where);
            case FLUID:
                if (c.topKeys.isEmpty()) return lang.get("dnc.fluidRemoved", "where", where);
                return lang.get("dnc.fluidAdded", "fluid", fluidName(c.topKeys.get(0)), "where", where);
            default:
                if (c.group == CellKind.Group.DUG) return lang.get("dnc.dugScatter", "where", where);
                return lang.get("dnc.builtScatter", "blocks", names(c), "where", where);
        }
    }

    private String names(Cluster c) {
        List<String> out = new ArrayList<>();
        for (String key : c.topKeys) {
            BlockInfo info = blocks.byKey(key);
            String name = info == null ? key : info.displayName;
            out.add(name.toLowerCase(Locale.ROOT));
        }
        return lang.list(out);
    }

    private static String fluidName(String key) {
        return key.replace('_', ' ').toLowerCase(Locale.ROOT);
    }

    /** "starting 8 paces west of you, heading west and down": from the end nearest the player to the far end. */
    private String tunnel(Cluster c, Pos player) {
        Box b = c.box;
        boolean alongX = b.sizeX() >= b.sizeZ();
        int lo = alongX ? b.minX : b.minZ, hi = alongX ? b.maxX : b.maxZ;
        Pos a = endCentre(c, alongX, lo), z = endCentre(c, alongX, hi);
        Pos start = a, end = z;
        if (player.dist2(z) < player.dist2(a)) {
            start = z;
            end = a;
        }
        int dx = end.x - start.x, dy = end.y - start.y, dz = end.z - start.z;
        int length = (int) Math.round(Math.sqrt((double) dx * dx + (double) dy * dy + (double) dz * dz)) + 1;
        String dir = Words.direction(lang, dx, dz);
        if (dy <= -3) dir = lang.get("dnc.headingDown", "dir", dir);
        else if (dy >= 3) dir = lang.get("dnc.headingUp", "dir", dir);
        return lang.get("dnc.tunnel", "n", Words.roundPaces(length), "start", startPhrase(player, start), "dir", dir);
    }

    private String startPhrase(Pos player, Pos start) {
        int dx = start.x - player.x, dy = start.y - player.y, dz = start.z - player.z;
        int flat = (int) Math.round(Math.sqrt((double) dx * dx + (double) dz * dz));
        if (flat <= 1) return Words.where(lang, player, start);
        String dist = Words.paces(lang, flat), dir = Words.direction(lang, dx, dz);
        if (Math.abs(dy) <= 1) return lang.get("dnc.ofYou", "dist", dist, "dir", dir);
        return lang.get("dnc.ofYouLevel", "dist", dist, "dir", dir, "level", Words.level(lang, dy));
    }

    private static Pos endCentre(Cluster c, boolean alongX, int at) {
        long sx = 0, sy = 0, sz = 0;
        int n = 0;
        for (ChangeSet.Change k : c.cells) {
            if ((alongX ? k.x : k.z) != at) continue;
            sx += k.x;
            sy += k.y;
            sz += k.z;
            n++;
        }
        return new Pos((int) Math.round((double) sx / n), (int) Math.round((double) sy / n), (int) Math.round((double) sz / n));
    }
}
