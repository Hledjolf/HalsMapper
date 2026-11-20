package halsmapper.core.util;

/**
 * The ecosystem's reproducible random numbers (MOD-FOLDER-STANDARD.md, "The portable subset"): xorshift32 with
 * shifts 13, 17, 5 on an unsigned 32-bit state. Used only where a choice must look arbitrary but stay the same
 * run to run (a vague marker's pin). Never seeded from the clock.
 */
public final class XorShift32 {
    private int state;

    public XorShift32(int seed) {
        this.state = seed == 0 ? 0x9E3779B9 : seed;
    }

    /** The stream for independent roller i: seed XOR (0x9E3779B9 * (i + 1)) mod 2^32. */
    public static XorShift32 stream(int seed, int i) {
        return new XorShift32(seed ^ (0x9E3779B9 * (i + 1)));
    }

    /** The next value as an unsigned 32-bit number in a long. */
    public long next() {
        int x = state;
        x ^= x << 13;
        x ^= x >>> 17;
        x ^= x << 5;
        state = x;
        return x & 0xffffffffL;
    }

    /** 0..bound-1, by modulo (the slight bias doesn't matter for its uses). */
    public int below(int bound) {
        return (int) (next() % bound);
    }
}
