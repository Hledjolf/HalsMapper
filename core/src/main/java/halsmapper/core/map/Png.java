package halsmapper.core.map;

/**
 * A PNG writer in plain code (design V1.3 §4, renderer 3): 8-bit RGB, no interlace, one zlib stream of DEFLATE
 * "stored" (uncompressed) blocks, CRC-32 and Adler-32 computed by hand. Files are larger than a compressing
 * encoder's, but every core language writes the same bytes.
 */
public final class Png {
    private Png() {}

    private static final int[] CRC_TABLE = new int[256];

    static {
        for (int n = 0; n < 256; n++) {
            int c = n;
            for (int k = 0; k < 8; k++) c = (c & 1) != 0 ? 0xEDB88320 ^ (c >>> 1) : c >>> 1;
            CRC_TABLE[n] = c;
        }
    }

    /** CRC-32 (ISO-HDLC, as zlib and PNG use) of bytes [off, off+len). */
    public static int crc32(byte[] b, int off, int len) {
        int c = 0xFFFFFFFF;
        for (int i = off; i < off + len; i++) c = CRC_TABLE[(c ^ b[i]) & 0xff] ^ (c >>> 8);
        return ~c;
    }

    /** Adler-32 of bytes [off, off+len). */
    public static int adler32(byte[] b, int off, int len) {
        int a = 1, s = 0;
        for (int i = off; i < off + len; i++) {
            a = (a + (b[i] & 0xff)) % 65521;
            s = (s + a) % 65521;
        }
        return (s << 16) | a;
    }

    /** A growable byte buffer. */
    static final class Bytes {
        byte[] buf = new byte[1024];
        int len;

        void ensure(int more) {
            if (len + more <= buf.length) return;
            int cap = buf.length;
            while (cap < len + more) cap *= 2;
            byte[] n = new byte[cap];
            System.arraycopy(buf, 0, n, 0, len);
            buf = n;
        }

        void u8(int v) {
            ensure(1);
            buf[len++] = (byte) v;
        }

        void u32(int v) {
            u8(v >>> 24);
            u8(v >>> 16);
            u8(v >>> 8);
            u8(v);
        }

        void put(byte[] b, int off, int n) {
            ensure(n);
            System.arraycopy(b, off, buf, len, n);
            len += n;
        }

        byte[] done() {
            byte[] out = new byte[len];
            System.arraycopy(buf, 0, out, 0, len);
            return out;
        }
    }

    private static void chunk(Bytes out, String type, byte[] data, int len) {
        out.u32(len);
        int start = out.len;
        for (int i = 0; i < 4; i++) out.u8(type.charAt(i));
        out.put(data, 0, len);
        out.u32(crc32(out.buf, start, len + 4));
    }

    /** The zlib stream of DEFLATE stored blocks around {@code raw}. */
    static byte[] zlibStored(byte[] raw) {
        Bytes z = new Bytes();
        z.u8(0x78);
        z.u8(0x01);
        int pos = 0;
        do {
            int n = Math.min(65535, raw.length - pos);
            boolean last = pos + n >= raw.length;
            z.u8(last ? 1 : 0);
            z.u8(n & 0xff);
            z.u8(n >>> 8);
            z.u8(~n & 0xff);
            z.u8((~n >>> 8) & 0xff);
            z.put(raw, pos, n);
            pos += n;
        } while (pos < raw.length);
        z.u32(adler32(raw, 0, raw.length));
        return z.done();
    }

    /** A PNG from {@code rgb}: width × height pixels, 3 bytes each, rows top to bottom. */
    public static byte[] encodeRgb(int width, int height, byte[] rgb) {
        if (width <= 0 || height <= 0 || rgb.length != width * height * 3) throw new IllegalArgumentException("bad image size");
        Bytes out = new Bytes();
        int[] sig = {0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
        for (int s : sig) out.u8(s);
        Bytes ih = new Bytes();
        ih.u32(width);
        ih.u32(height);
        ih.u8(8); // bit depth
        ih.u8(2); // colour type: RGB
        ih.u8(0); // compression
        ih.u8(0); // filter
        ih.u8(0); // interlace
        chunk(out, "IHDR", ih.buf, ih.len);
        int row = width * 3;
        byte[] raw = new byte[height * (row + 1)];
        for (int y = 0; y < height; y++) {
            raw[y * (row + 1)] = 0; // filter: none
            System.arraycopy(rgb, y * row, raw, y * (row + 1) + 1, row);
        }
        byte[] z = zlibStored(raw);
        chunk(out, "IDAT", z, z.length);
        chunk(out, "IEND", new byte[0], 0);
        return out.done();
    }
}
