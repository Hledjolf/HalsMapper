package halsmapper.hytale.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A {@code /hm} line split into words, with the option words finders take ({@code radius N}, {@code up N},
 * {@code down N}, {@code exposed}, {@code all}, {@code mark}). No game types, so it's tested without a server.
 */
public final class Args {
    public final List<String> words = new ArrayList<>();
    /** Words that weren't options, in order (after the subcommand words the caller removes). */
    public final List<String> rest = new ArrayList<>();
    public Integer radius;
    public Integer up;
    public Integer down;
    public boolean all;
    public boolean exposed;
    public boolean mark;
    public String problem;

    /** Splits on spaces and tabs; drops a leading {@code hm} or {@code /hm}. */
    public static List<String> split(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        StringBuilder w = new StringBuilder();
        for (int i = 0; i <= raw.length(); i++) {
            char c = i < raw.length() ? raw.charAt(i) : ' ';
            if (c == ' ' || c == '\t') {
                if (w.length() > 0) out.add(w.toString());
                w.setLength(0);
            } else {
                w.append(c);
            }
        }
        if (!out.isEmpty()) {
            String first = out.get(0).toLowerCase(Locale.ROOT);
            if (first.equals("hm") || first.equals("/hm")) out.remove(0);
        }
        return out;
    }

    /** Reads the option words from {@code words} starting at {@code from}; the other words go to {@link #rest}. */
    public static Args options(List<String> words, int from) {
        Args a = new Args();
        a.words.addAll(words);
        for (int i = from; i < words.size(); i++) {
            String w = words.get(i).toLowerCase(Locale.ROOT);
            switch (w) {
                case "radius":
                case "up":
                case "down": {
                    if (i + 1 >= words.size()) {
                        a.problem = w + " needs a number";
                        return a;
                    }
                    Integer n = number(words.get(++i));
                    if (n == null || n < 0) {
                        a.problem = w + " needs a whole number, not " + words.get(i);
                        return a;
                    }
                    if (w.equals("radius")) a.radius = n;
                    else if (w.equals("up")) a.up = n;
                    else a.down = n;
                    break;
                }
                case "all": a.all = true; break;
                case "exposed": a.exposed = true; break;
                case "mark": a.mark = true; break;
                default: a.rest.add(words.get(i));
            }
        }
        if (a.all && a.exposed) a.problem = "use exposed or all, not both";
        return a;
    }

    /** A whole number, or null. */
    public static Integer number(String s) {
        if (s == null || s.isEmpty() || s.length() > 9) return null;
        int start = s.charAt(0) == '-' ? 1 : 0;
        if (start == s.length()) return null;
        for (int i = start; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return null;
        }
        return Integer.parseInt(s);
    }

    /** {@code words[from..]} joined with spaces. */
    public static String join(List<String> words, int from) {
        StringBuilder b = new StringBuilder();
        for (int i = from; i < words.size(); i++) {
            if (b.length() > 0) b.append(' ');
            b.append(words.get(i));
        }
        return b.toString();
    }
}
