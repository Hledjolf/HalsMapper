package halsmapper.core.inventory;

/** Little-endian bytes, LEB128 varints and UTF-8 strings, written by hand (portable subset). */
public final class ByteWriter {
    private byte[] buf = new byte[256];
    private int len;

    private void need(int n) {
        if (len + n <= buf.length) return;
        int cap = buf.length;
        while (cap < len + n) cap *= 2;
        byte[] b = new byte[cap];
        System.arraycopy(buf, 0, b, 0, len);
        buf = b;
    }

    public ByteWriter u8(int v) {
        need(1);
        buf[len++] = (byte) v;
        return this;
    }

    public ByteWriter u16(int v) {
        if (v < 0 || v > 0xffff) throw new IllegalArgumentException("u16 out of range: " + v);
        u8(v);
        return u8(v >>> 8);
    }

    public ByteWriter i16(int v) {
        if (v < Short.MIN_VALUE || v > Short.MAX_VALUE) throw new IllegalArgumentException("i16 out of range: " + v);
        u8(v);
        return u8(v >>> 8);
    }

    public ByteWriter i32(int v) {
        u8(v);
        u8(v >>> 8);
        u8(v >>> 16);
        return u8(v >>> 24);
    }

    /** Unsigned varint (LEB128) of a non-negative long. */
    public ByteWriter varint(long v) {
        if (v < 0) throw new IllegalArgumentException("varint is unsigned: " + v);
        while (v >= 0x80) {
            u8((int) (v & 0x7f) | 0x80);
            v >>>= 7;
        }
        return u8((int) v);
    }

    /** Signed varint, zig-zag encoded. */
    public ByteWriter svarint(long v) {
        return varint((v << 1) ^ (v >> 63));
    }

    /** u16 byte length, then UTF-8. */
    public ByteWriter string(String s) {
        ByteWriter tmp = new ByteWriter();
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 0x80) {
                tmp.u8(cp);
            } else if (cp < 0x800) {
                tmp.u8(0xc0 | (cp >> 6)).u8(0x80 | (cp & 0x3f));
            } else if (cp < 0x10000) {
                tmp.u8(0xe0 | (cp >> 12)).u8(0x80 | ((cp >> 6) & 0x3f)).u8(0x80 | (cp & 0x3f));
            } else {
                tmp.u8(0xf0 | (cp >> 18)).u8(0x80 | ((cp >> 12) & 0x3f)).u8(0x80 | ((cp >> 6) & 0x3f)).u8(0x80 | (cp & 0x3f));
            }
        }
        u16(tmp.len);
        return bytes(tmp.buf, tmp.len);
    }

    public ByteWriter bytes(byte[] b, int n) {
        need(n);
        System.arraycopy(b, 0, buf, len, n);
        len += n;
        return this;
    }

    /** Another writer's content, preceded by its length as a u32. */
    public ByteWriter block(ByteWriter w) {
        i32(w.len);
        return bytes(w.buf, w.len);
    }

    public int length() {
        return len;
    }

    public byte[] toBytes() {
        byte[] out = new byte[len];
        System.arraycopy(buf, 0, out, 0, len);
        return out;
    }
}
