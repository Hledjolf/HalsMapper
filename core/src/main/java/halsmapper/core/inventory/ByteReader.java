package halsmapper.core.inventory;

/** Reads what {@link ByteWriter} writes. Running past the end throws {@link Truncated}. */
public final class ByteReader {
    /** The data ended early or is malformed. */
    public static final class Truncated extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public Truncated(String what) {
            super(what, null, false, false);
        }
    }

    private final byte[] buf;
    private int pos;
    private final int end;

    public ByteReader(byte[] buf) {
        this(buf, 0, buf.length);
    }

    public ByteReader(byte[] buf, int from, int to) {
        this.buf = buf;
        this.pos = from;
        this.end = to;
    }

    public int u8() {
        if (pos >= end) throw new Truncated("unexpected end of data");
        return buf[pos++] & 0xff;
    }

    public int u16() {
        return u8() | (u8() << 8);
    }

    public int i16() {
        return (short) u16();
    }

    public int i32() {
        return u8() | (u8() << 8) | (u8() << 16) | (u8() << 24);
    }

    public long varint() {
        long v = 0;
        int shift = 0;
        while (true) {
            int b = u8();
            v |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) return v;
            shift += 7;
            if (shift > 63) throw new Truncated("varint too long");
        }
    }

    public long svarint() {
        long z = varint();
        return (z >>> 1) ^ -(z & 1);
    }

    /** A varint that must fit an int. */
    public int ivarint() {
        long v = varint();
        if (v > Integer.MAX_VALUE) throw new Truncated("number too large");
        return (int) v;
    }

    public int isvarint() {
        long v = svarint();
        if (v > Integer.MAX_VALUE || v < Integer.MIN_VALUE) throw new Truncated("number too large");
        return (int) v;
    }

    public String string() {
        int n = u16();
        if (pos + n > end) throw new Truncated("string runs past the end");
        StringBuilder b = new StringBuilder();
        int stop = pos + n;
        while (pos < stop) {
            int c = buf[pos++] & 0xff;
            int cp;
            int more;
            if (c < 0x80) {
                cp = c;
                more = 0;
            } else if (c >= 0xf0) {
                cp = c & 0x07;
                more = 3;
            } else if (c >= 0xe0) {
                cp = c & 0x0f;
                more = 2;
            } else if (c >= 0xc0) {
                cp = c & 0x1f;
                more = 1;
            } else {
                throw new Truncated("bad UTF-8");
            }
            for (int k = 0; k < more; k++) {
                if (pos >= stop) throw new Truncated("bad UTF-8");
                cp = (cp << 6) | (buf[pos++] & 0x3f);
            }
            b.appendCodePoint(cp);
        }
        return b.toString();
    }

    /** A u32-length block (see {@link ByteWriter#block}): a reader over it, and this one skips past it. */
    public ByteReader block() {
        int n = i32();
        if (n < 0 || pos + n > end) throw new Truncated("block runs past the end");
        ByteReader r = new ByteReader(buf, pos, pos + n);
        pos += n;
        return r;
    }

    /** The next {@code n} bytes, copied. */
    public byte[] bytes(int n) {
        if (n < 0 || pos + n > end) throw new Truncated("bytes run past the end");
        byte[] out = new byte[n];
        System.arraycopy(buf, pos, out, 0, n);
        pos += n;
        return out;
    }

    public boolean atEnd() {
        return pos >= end;
    }
}
