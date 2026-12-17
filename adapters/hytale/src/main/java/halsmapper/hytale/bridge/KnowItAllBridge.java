package halsmapper.hytale.bridge;

import hledjolf.knowitall.api.Answer;
import hledjolf.knowitall.api.KnowItAll;
import hledjolf.knowitall.api.Result;
import hledjolf.knowitall.api.Source;
import hledjolf.knowitall.api.SubjectProvider;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Remembered landmarks (V1.1 §2.9.7) and creature knowledge (§4.3.7) through KnowItAll's stable contract ({@code knowitall.api}
 * 1.2, its §8, §12.5 and §12.7). Every reference to KnowItAll is in this class, touched only once KnowItAll is loaded.
 */
public final class KnowItAllBridge {
    public static final String OWNER = "Hledjolf:HalsMapper";

    private KnowItAllBridge() {}

    /** KnowItAll, or null when it isn't installed or hasn't started. */
    private static KnowItAll api() {
        try {
            return KnowItAll.lookup();
        } catch (LinkageError e) {
            return null;
        }
    }

    public static boolean present() {
        return api() != null;
    }

    /** A landmark's subject: {@code place:Hledjolf:HalsMapper/<id>}. */
    public static String subject(String landmarkId) {
        return "place:" + OWNER + "/" + landmarkId;
    }

    /** Registers the subject provider: every landmark of level 2 or 3, and its true facts. */
    public static boolean register(Supplier<List<String>> ids, Function<String, Map<String, Object>> facts, Consumer<String> warn) {
        KnowItAll k = api();
        if (k == null) return false;
        Result r = k.registerSubjectProvider(OWNER, new SubjectProvider() {
            @Override
            public List<String> subjects() {
                return ids.get().stream().map(KnowItAllBridge::subject).toList();
            }

            @Override
            public Map<String, Object> state(String subject) {
                String prefix = subject("");
                return subject.startsWith(prefix) ? facts.apply(subject.substring(prefix.length())) : null;
            }
        });
        if (!r.ok()) warn.accept("KnowItAll refused the landmark provider: " + r.reason());
        return r.ok();
    }

    /** A landmark's facts changed (new, renamed, gone: facts null). */
    public static void changed(String landmarkId, Map<String, Object> facts) {
        KnowItAll k = api();
        if (k != null) k.providerChanged(OWNER, subject(landmarkId), facts);
    }

    /** A player saw a landmark first-hand: encountered, where it is, and its described name. */
    public static void seen(String player, String landmarkId, Object position, String nameId) {
        KnowItAll k = api();
        if (k == null) return;
        String s = subject(landmarkId);
        k.learn(player, s, "encountered", true, Source.experience());
        k.learn(player, s, "located", position, Source.experience());
        if (nameId != null) k.learn(player, s, "name", nameId, Source.experience());
    }

    /** Proscenium's subject for a place, as KnowItAll keeps it (its §12.4). */
    public static String placeSubject(String locale) {
        return "place:Hledjolf:Proscenium/" + locale;
    }

    /**
     * Our declared facts on another mod's subject (its §12.3), such as the level on Proscenium's place (V1.1 §2.9.11 e).
     * True when KnowItAll took them; false when it isn't there, or the subject isn't yet.
     */
    public static boolean annotate(String subject, Map<String, Object> facts) {
        KnowItAll k = api();
        return k != null && k.providerChanged(OWNER, subject, facts).ok();
    }

    /**
     * Retires a landmark's own subject now that Proscenium's place stands for it: its facts last say which subject took
     * over ({@code Hledjolf:HalsMapper/supersededBy}; KnowItAll keeps a destroyed subject's last facts), then it's destroyed.
     * Players' entries about it stay, as past knowledge.
     */
    public static void retire(String landmarkId, Map<String, Object> facts, String by) {
        KnowItAll k = api();
        if (k == null) return;
        Map<String, Object> last = new java.util.LinkedHashMap<>(facts);
        last.put(OWNER + "/supersededBy", by);
        k.providerChanged(OWNER, subject(landmarkId), last);
        k.providerChanged(OWNER, subject(landmarkId), null);
    }

    /** Whether this player has an entry for a subject in Field Notes (the self-test's check of one entry, not two). */
    public static boolean hasEntry(String player, String subject) {
        KnowItAll k = api();
        return k != null && k.entry(player, subject) != null;
    }

    /** A player saw a landmark that is a Proscenium place first-hand: encountered and located, on the place's subject. Null, or why KnowItAll refused. */
    public static String seenPlace(String player, String subject, Object position) {
        KnowItAll k = api();
        if (k == null) return null;
        Result r = k.learn(player, subject, "encountered", true, Source.experience());
        if (!r.ok()) return r.reason();
        k.learn(player, subject, "located", position, Source.experience());
        return null;
    }

    /**
     * The name this player knows a landmark by: their own name for it if they gave one, else the newest of its names they
     * know (KnowItAll 1.3's {@code knownName}, KIA-029). Null when they don't know it, or KnowItAll is older than 1.3 (its
     * {@code EntryView.display} is a visibility, never a name).
     */
    public static String knownName(String player, String landmarkId) {
        return knownNameOf(player, subject(landmarkId));
    }

    /** The same for any subject (a landmark that is a Proscenium place is known by the place's). */
    public static String knownNameOf(String player, String subject) {
        KnowItAll k = api();
        if (k == null || !atLeast(k.apiVersion(), 1, 3)) return null;
        String n = k.knownName(player, subject);
        return n == null || n.isBlank() ? null : n;
    }

    /** {@code "1.3"} or {@code "1.3.0"} is at least 1.3. */
    static boolean atLeast(String version, int major, int minor) {
        if (version == null) return false;
        String[] p = version.trim().split("[.+-]");
        try {
            int a = Integer.parseInt(p[0]), b = p.length > 1 ? Integer.parseInt(p[1]) : 0;
            return a > major || a == major && b >= minor;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Whether a player knows of a creature (its NPC role): KnowItAll's "known of" (§12.5). */
    public static boolean knowsCreature(String player, String role) {
        KnowItAll k = api();
        return k != null && k.knows(player, "creature:" + role, null, 0) == Answer.TRUE;
    }
}
