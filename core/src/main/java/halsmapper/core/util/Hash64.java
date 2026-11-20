package halsmapper.core.util;

/**
 * A 64-bit hash carried as two 32-bit halves (V1.0 §2.1: "two ints", so every core language computes it the
 * same way): two FNV-1a streams with different offsets, fed the same 32-bit words. Not cryptographic; it only
 * tells "probably unchanged" from "changed".
 */
public final class Hash64 {
    private static final int PRIME = 0x01000193;
    private int hi = 0x811c9dc5;
    private int lo = 0x050c5d1f;

    public Hash64 add(int word) {
        for (int i = 0; i < 4; i++) {
            int b = (word >>> (i * 8)) & 0xff;
            hi = (hi ^ b) * PRIME;
            lo = (lo ^ (b ^ 0x5a)) * PRIME;
        }
        return this;
    }

    public Hash64 add(String s) {
        for (int i = 0; i < s.length(); i++) add(s.charAt(i));
        return add(s.length());
    }

    public int hi() {
        return hi;
    }

    public int lo() {
        return lo;
    }

    /** One 32-bit value from a string, for seeds. */
    public static int of(String s) {
        Hash64 h = new Hash64();
        h.add(s);
        return h.hi ^ h.lo;
    }
}
