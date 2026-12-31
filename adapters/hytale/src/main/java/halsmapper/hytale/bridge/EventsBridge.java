package halsmapper.hytale.bridge;

import hledjolf.conditions.api.Answer;
import hledjolf.conditions.api.Conditions;
import hledjolf.conditions.api.Evaluation;
import hledjolf.conditions.api.JsonObjectView;
import hledjolf.conditions.api.Registered;
import hledjolf.conditions.api.TypeRegistration;
import hledjolf.events.api.EventTypeRegistration;
import hledjolf.events.api.Events;

import java.util.function.Consumer;

/**
 * Hal's Mapper's two events on CommandDeck's bus, and its three conditions in its library (V1.2 §2.10.1; QG-D133: quests on
 * QuestGenerator 1.0.1 complete on conditions, so each event has a condition that's true once a player has had it; a route found or marked has a condition alone).
 * Touched only through {@link #install}, which says false when CommandDeck is too old to have them.
 */
public final class EventsBridge {
    public static final String OWNER = "Hledjolf:HalsMapper";
    public static final String DESCRIBED = "halsmapper.described", SEEN = "halsmapper.landmark_seen";
    public static final String DESCRIBED_CONDITION = "halsmapper.described", SEEN_CONDITION = "halsmapper.landmark_seen",
        ROUTED_CONDITION = "halsmapper.routed";

    private static final String WITHIN = "\"within\": {\"type\": \"integer\", \"minimum\": 1, \"description\": \"only if it happened within this many seconds; ever by default\"}";
    private static final String DESCRIBED_SCHEMA = "{\"type\": \"object\", \"required\": [\"player\", \"world\", \"pos\"], \"properties\": {"
        + "\"player\": {\"type\": \"string\"}, \"world\": {\"type\": \"string\"},"
        + "\"pos\": {\"type\": \"object\", \"properties\": {\"x\": {\"type\": \"integer\"}, \"y\": {\"type\": \"integer\"}, \"z\": {\"type\": \"integer\"}}},"
        + "\"site\": {\"type\": [\"string\", \"null\"]}, \"landmark\": {\"type\": [\"string\", \"null\"]},"
        + "\"signs\": {\"type\": \"array\", \"items\": {\"type\": \"string\"}}}}";
    private static final String SEEN_SCHEMA = "{\"type\": \"object\", \"required\": [\"player\", \"landmark\", \"level\"], \"properties\": {"
        + "\"player\": {\"type\": \"string\"}, \"landmark\": {\"type\": \"string\"}, \"level\": {\"type\": \"integer\"},"
        + "\"world\": {\"type\": \"string\"}, \"name\": {\"type\": \"string\"}}}";
    private static final String DESCRIBED_CONDITION_SCHEMA = "{\"type\": \"object\", \"required\": [\"type\"], \"properties\": {"
        + "\"type\": {\"const\": \"halsmapper.described\"},"
        + "\"landmark\": {\"type\": \"string\", \"description\": \"a landmark id, or any: the description named a landmark\"},"
        + "\"signs\": {\"type\": \"string\", \"description\": \"a creature role, or any: the description gave signs of it\"}, " + WITHIN + "}}";
    private static final String SEEN_CONDITION_SCHEMA = "{\"type\": \"object\", \"required\": [\"type\"], \"properties\": {"
        + "\"type\": {\"const\": \"halsmapper.landmark_seen\"},"
        + "\"landmark\": {\"type\": \"string\", \"description\": \"a landmark id; any by default\"},"
        + "\"level\": {\"type\": \"integer\", \"minimum\": 2, \"maximum\": 3}, " + WITHIN + "}}";
    private static final String ROUTED_CONDITION_SCHEMA = "{\"type\": \"object\", \"required\": [\"type\"], \"properties\": {"
        + "\"type\": {\"const\": \"halsmapper.routed\"},"
        + "\"shown\": {\"type\": \"boolean\", \"description\": \"true: the way was marked on their map; false, the default: a way was found\"}, " + WITHIN + "}}";

    private EventsBridge() {}

    /** How many of the three conditions CommandDeck refused at install: the self-test's. */
    public static volatile int refusals;

    /** Whether a player has had a thing: ever ({@code withinSeconds} 0), or within that many seconds. */
    public interface Had {
        boolean test(String player, String what, int withinSeconds);
    }


    /**
     * {@code had}: whether a player has had a thing ({@code described}, {@code described:landmark:<id>},
     * {@code described:signs:<role>}, {@code seen}, {@code seen:<id>}, {@code seen:level:<n>}, {@code routed}, {@code routed:shown}). Problems go to {@code warn}.
     */
    public static boolean install(Had had, Consumer<String> warn) {
        Events bus;
        Conditions lib;
        try {
            bus = Events.lookup();
            lib = Conditions.lookup();
        } catch (LinkageError e) {
            warn.accept("CommandDeck has no event bus here (1.4.0 or later has): no halsmapper.described or landmark_seen events");
            return false;
        }
        if (bus != null) {
            note(bus.registerEventType(new EventTypeRegistration(DESCRIBED, OWNER, DESCRIBED_SCHEMA,
                "A player was told what a place looks like (/hm describe, or another mod's describeSite).", "1.1.0")).ok(), DESCRIBED, warn);
            note(bus.registerEventType(new EventTypeRegistration(SEEN, OWNER, SEEN_SCHEMA,
                "A player saw a landmark of level 2 or 3 for the first time.", "1.1.0")).ok(), SEEN, warn);
        }
        if (lib != null) {
            Registered a = lib.registerType(new TypeRegistration(DESCRIBED_CONDITION, OWNER, DESCRIBED_CONDITION_SCHEMA, (c, ctx) -> {
                if (ctx.actor() == null) return Evaluation.unknown("no player");
                String lm = c.string("landmark"), signs = c.string("signs");
                String key = lm != null ? (lm.equals("any") ? "described:landmark" : "described:landmark:" + lm)
                    : signs != null ? (signs.equals("any") ? "described:signs" : "described:signs:" + signs) : "described";
                return Evaluation.of(Answer.of(had.test(ctx.actor(), key, within(c))));
            }, "True once the player has been told what a place looks like: any place, one naming a landmark, or one with signs of a creature."));
            Registered b = lib.registerType(new TypeRegistration(SEEN_CONDITION, OWNER, SEEN_CONDITION_SCHEMA, (c, ctx) -> {
                if (ctx.actor() == null) return Evaluation.unknown("no player");
                String lm = c.string("landmark");
                java.math.BigDecimal level = c.number("level");
                String key = lm != null && !lm.equals("any") ? "seen:" + lm : level != null ? "seen:level:" + level.intValue() : "seen";
                return Evaluation.of(Answer.of(had.test(ctx.actor(), key, within(c))));
            }, "True once the player has seen a landmark of level 2 or 3: any, a given one, or one of a level."));
            Registered r = lib.registerType(new TypeRegistration(ROUTED_CONDITION, OWNER, ROUTED_CONDITION_SCHEMA, (c, ctx) -> {
                if (ctx.actor() == null) return Evaluation.unknown("no player");
                return Evaluation.of(Answer.of(had.test(ctx.actor(), Boolean.TRUE.equals(c.bool("shown")) ? "routed:shown" : "routed", within(c))));
            }, "True once the player has been given a way on foot to a place, or has had it marked on their map."));
            refusals = (a.ok() ? 0 : 1) + (b.ok() ? 0 : 1) + (r.ok() ? 0 : 1);
            note(r.ok(), ROUTED_CONDITION + " (condition): " + r.reason(), warn);
            note(a.ok(), DESCRIBED_CONDITION + " (condition): " + a.reason(), warn);
            note(b.ok(), SEEN_CONDITION + " (condition): " + b.reason(), warn);
        }
        return bus != null;
    }

    private static int within(JsonObjectView c) {
        java.math.BigDecimal w = c.number("within");
        return w == null ? 0 : Math.max(1, w.intValue());
    }

    private static void note(boolean ok, String what, Consumer<String> warn) {
        if (!ok) warn.accept("CommandDeck refused " + what);
    }

    /** Emits. Any thread. */
    public static void emit(String type, String json, String world) {
        try {
            Events bus = Events.lookup();
            // No heard(): that is CommandDeck 1.4.2's, and the payload is small.
            if (bus != null) bus.emit(type, json, world, null);
        } catch (LinkageError e) {
            // CommandDeck without the bus: no events.
        }
    }
}
