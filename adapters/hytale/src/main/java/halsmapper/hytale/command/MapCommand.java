package halsmapper.hytale.command;

import com.hypixel.hytale.server.core.universe.world.World;
import halsmapper.core.describe.SiteDescriber;
import halsmapper.core.directions.OverlandPlanner;
import halsmapper.core.geom.Pos;
import halsmapper.core.hunt.Hunt;
import halsmapper.core.map.MapMaker;
import halsmapper.core.map.MapPainter;
import halsmapper.core.map.Sheet;
import halsmapper.core.network.Network;
import halsmapper.core.path.PathFinder;
import halsmapper.core.path.PathOptions;
import halsmapper.core.path.Route;
import halsmapper.core.survey.AreaJob;
import halsmapper.core.survey.Survey;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.WorldView;
import halsmapper.hytale.Mapper;
import halsmapper.hytale.WorldState;
import halsmapper.hytale.work.WorkRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * {@code /hm map route [plain|worn|decoy]} and {@code /hm map hunt <id> [plain|worn|decoy]} (operators; design
 * V1.3 §5): the Treasure Map Maker's sheets written as PNGs (renderer 3) and text maps (renderer 2) to
 * {@code <world>/mods/HalsMapper/maps/}. The in-game page (renderer 1) waits on probe P8a's client check.
 */
final class MapCommand {
    private MapCommand() {}

    static void run(HmCommand cmd, Mapper m, HmCommand.Caller c, List<String> words) {
        String what = words.size() > 1 ? words.get(1).toLowerCase(Locale.ROOT) : "";
        switch (what) {
            case "route": route(cmd, m, c, words); return;
            case "hunt": hunt(m, c, words); return;
            default: c.tell("cmd.map.usage");
        }
    }

    private static String difficulty(List<String> words, int at) {
        if (words.size() <= at) return "plain";
        String d = words.get(at).toLowerCase(Locale.ROOT);
        return d.equals("worn") || d.equals("decoy") ? d : "plain";
    }

    /** The caller's last {@code /hm route}: its stretch through the caves, with the walk to it when there is one. */
    private static void route(HmCommand cmd, Mapper m, HmCommand.Caller c, List<String> words) {
        Route r = null;
        Network net = null;
        List<Pos> before = List.of();
        HmCommand.LastRoute last = cmd.routes.get(c.id);
        WorldState ws;
        synchronized (m.lock) {
            if (last != null && last.legs() != null) {
                for (halsmapper.core.places.WalkRoute.Leg leg : last.legs()) {
                    if (leg.overland() && r == null) {
                        before = leg.route.polyline;
                    } else if (!leg.overland() && !leg.route.nodes.isEmpty()) {
                        // The last cave: the one the target is in, when it's in one.
                        if (r != null) before = List.of();
                        r = leg.route;
                        net = leg.net;
                    }
                }
            }
            ws = m.world(c.world.getName());
        }
        if (r == null || net == null || ws == null || !c.world.getName().equals(last.world())) {
            c.tell("cmd.route.noRoute");
            return;
        }
        MapMaker.Input in = input(m, ws, net, r, "route-" + r.nodes.get(r.nodes.size() - 1));
        in.overland.addAll(before);
        write(m, c, "route", in, difficulty(words, 2));
    }

    /** A hunt's map: its area from the survey, the route from the entrance to the site, and the overland way in. */
    private static void hunt(Mapper m, HmCommand.Caller c, List<String> words) {
        if (words.size() < 3 || m.hunts == null) {
            c.tell("cmd.map.usage");
            return;
        }
        World w = c.world;
        Hunt h = m.hunts.hunt(w, words.get(2));
        if (h == null) {
            c.tell("cmd.map.noHunt", "id", words.get(2));
            return;
        }
        Survey sv = m.surveys.forWorld(w.getName());
        WorldState ws;
        synchronized (m.lock) {
            ws = m.world(w.getName());
        }
        if (sv == null || ws == null) {
            c.tell("cmd.map.noSurvey");
            return;
        }
        String diff = difficulty(words, 3);
        Pos from = h.entrancePos != null ? h.entrancePos : h.start;
        int radius = m.settings.surveySearchRadius;
        AreaJob area = AreaJob.around(sv, h.start.x, h.start.z, radius, m.surveys.noWorkers());
        c.tell("cmd.map.working");
        c.later();
        String refused = m.submit("map " + h.id, WorkRunner.Priority.NORMAL, w.getName(), c.id.toString(), area, st -> {
            try {
                answer(m, c, h, ws, area, from, diff, st);
            } finally {
                c.answeredOne();
            }
        });
        if (refused != null) {
            c.answeredOne();
            c.tell("cmd.failed", "why", refused);
        }
    }

    /** The hunt map's job has finished: draw the map, or say why not. */
    private static void answer(Mapper m, HmCommand.Caller c, Hunt h, WorldState ws, AreaJob area, Pos from, String diff, Stepper.Status st) {
        if (st != Stepper.Status.DONE || area.network() == null) {
            c.tell("cmd.map.failed");
            return;
        }
        Network net = area.network();
        Route r = PathFinder.find(net, PathFinder.End.pos(from), PathFinder.End.node(h.siteId), null, PathOptions.defaults());
        if (r == null) {
            c.tell("cmd.route.none");
            return;
        }
        MapMaker.Input in = input(m, ws, net, r, h.id);
        in.treasure = h.sitePos;
        if (h.entrancePos != null && !h.entrancePos.equals(h.start)) {
            // From the survey's records where surveyed (the area job just surveyed the hunt's area), else the world.
            OverlandPlanner.Plan plan = OverlandPlanner.plan(ws.surface(), h.start, h.entrancePos, new OverlandPlanner.Params());
            in.overland.add(h.start);
            in.overland.addAll(plan.cells);
            in.overland.add(h.entrancePos);
        }
        write(m, c, "hunt-" + h.id, in, diff);
    }

    private static MapMaker.Input input(Mapper m, WorldState ws, Network net, Route r, String seed) {
        MapMaker.Input in = new MapMaker.Input();
        in.view = new WorldView(ws.chunks);
        in.net = net;
        in.route = r;
        in.seed = seed;
        in.lang = m.lang;
        in.describer = new SiteDescriber(m.lang, ws.chunks.blocks(), m.describer());
        return in;
    }

    /** Makes the sheets (on the world's thread: they read the world) and writes them. */
    private static void write(Mapper m, HmCommand.Caller c, String name, MapMaker.Input in, String difficulty) {
        MapMaker.Options o = new MapMaker.Options();
        o.difficulty = difficulty;
        MapMaker.TreasureMap map = MapMaker.make(in, o);
        if (map.sheets.isEmpty()) {
            c.tell("cmd.map.failed");
            return;
        }
        Path dir = m.worldFolder(c.world.getName());
        if (dir == null) {
            c.tell("cmd.map.failed");
            return;
        }
        dir = dir.resolve("maps");
        MapPainter.Options po = new MapPainter.Options();
        for (Sheet sh : map.sheets) {
            String base = name + "-sheet" + sh.number;
            m.files.writeBytes(dir.resolve(base + ".png"), MapPainter.png(sh, po));
            m.files.writeBytes(dir.resolve(base + ".txt"), (sh.title + "\n" + sh.text()).getBytes(StandardCharsets.UTF_8));
        }
        c.tell("cmd.map.written", "n", map.sheets.size(), "dir", dir.toString());
    }
}
