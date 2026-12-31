package halsmapper.hytale.world;

import halsmapper.core.inventory.Store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Hal's Mapper's files for each world (design README §6): {@code <world folder>/mods/HalsMapper/}, with the
 * inventory's region files under {@code inventory/}. Every write goes to a temporary file first and is then moved
 * over the old one, so a crash never leaves half a file. Problems are logged, never thrown into the core.
 */
public final class FileStore implements Store {
    private final Function<String, Path> worldFolder;
    private final Consumer<String> warn;

    /** @param worldFolder a world's name to its Hal's Mapper folder, or null when the world is gone */
    public FileStore(Function<String, Path> worldFolder, Consumer<String> warn) {
        this.worldFolder = worldFolder;
        this.warn = warn;
    }

    private Path region(String world, int rx, int rz) {
        Path f = worldFolder.apply(world);
        return f == null ? null : f.resolve("inventory").resolve(rx + "_" + rz + ".hmi");
    }

    @Override
    public byte[] readRegion(String world, int rx, int rz) {
        return readBytes(region(world, rx, rz));
    }

    @Override
    public void writeRegion(String world, int rx, int rz, byte[] data) {
        writeBytes(region(world, rx, rz), data);
    }

    /** A text file in the world's folder ({@code markers.json}); null when there is none. */
    public String readText(String world, String name) {
        Path f = worldFolder.apply(world);
        byte[] b = f == null ? null : readBytes(f.resolve(name));
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    public void writeText(String world, String name, String text) {
        Path f = worldFolder.apply(world);
        if (f != null) writeBytes(f.resolve(name), text.getBytes(StandardCharsets.UTF_8));
    }

    public byte[] readBytes(Path p) {
        if (p == null || !Files.isRegularFile(p)) return null;
        try {
            return Files.readAllBytes(p);
        } catch (IOException e) {
            warn.accept("couldn't read " + p + ": " + e.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Survey region files: the core's codec is plain; on disk it's compressed ("HMNZ" + a zlib stream of the
    // plain bytes). Plain files (older schemas, "HMN1") still read as they are.
    // ---------------------------------------------------------------------------------------------------

    private static final byte[] ZMAGIC = {'H', 'M', 'N', 'Z'};

    /** The plain bytes compressed for the disk (on the save thread, outside the core's lock). */
    public static byte[] compressSurvey(byte[] plain) {
        java.util.zip.Deflater d = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED);
        try {
            d.setInput(plain);
            d.finish();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(plain.length / 3 + 64);
            out.write(ZMAGIC, 0, 4);
            byte[] buf = new byte[64 * 1024];
            while (!d.finished()) {
                int n = d.deflate(buf);
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            d.end();
        }
    }

    private static boolean compressed(byte[] head) {
        return head != null && head.length >= 4 && head[0] == 'H' && head[1] == 'M' && head[2] == 'N' && head[3] == 'Z';
    }

    /** A survey region file's plain bytes; null when there's none, or it can't be read. Any thread. */
    public byte[] readSurvey(Path p) {
        byte[] raw = readBytes(p);
        if (!compressed(raw)) return raw;
        java.util.zip.Inflater inf = new java.util.zip.Inflater();
        try {
            inf.setInput(raw, 4, raw.length - 4);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(raw.length * 4);
            byte[] buf = new byte[64 * 1024];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) throw new java.util.zip.DataFormatException("cut short");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (java.util.zip.DataFormatException e) {
            warn.accept("couldn't read " + p + ": " + e.getMessage());
            return null;
        } finally {
            inf.end();
        }
    }

    /** The first {@code max} plain bytes of a survey region file (its index), reading only what that takes. */
    public byte[] readSurveyHead(Path p, int max) {
        if (p == null || !Files.isRegularFile(p)) return null;
        try (java.io.InputStream in = new java.io.BufferedInputStream(Files.newInputStream(p))) {
            byte[] magic = in.readNBytes(4);
            if (!compressed(magic)) {
                byte[] rest = in.readNBytes(Math.max(0, max - magic.length));
                byte[] all = java.util.Arrays.copyOf(magic, magic.length + rest.length);
                System.arraycopy(rest, 0, all, magic.length, rest.length);
                return all;
            }
            try (java.io.InputStream z = new java.util.zip.InflaterInputStream(in)) {
                return z.readNBytes(max);
            }
        } catch (IOException e) {
            warn.accept("couldn't read " + p + ": " + e.getMessage());
            return null;
        }
    }

    /** The inventory region file's path; null when the world has no folder. */
    public Path regionPath(String world, int rx, int rz) {
        return region(world, rx, rz);
    }

    /**
     * Writes gathered under the core's lock and done after it's let go. A save used to hold the lock while it
     * encoded and wrote every changed region (megabytes of survey regions), so a job stepping on a world's thread
     * waited for the disk: the self-test of 2026-11-11 logged an 82 ms step on the background survey at the moment of
     * the first periodic save. Bytes made under the lock are given as they are; ones that can be made outside it
     * (the survey's regions, from a snapshot of the record list) are given as a supplier.
     */
    public static final class Batch {
        private final java.util.List<Path> paths = new java.util.ArrayList<>();
        private final java.util.List<java.util.function.Supplier<byte[]>> data = new java.util.ArrayList<>();

        public void add(Path p, byte[] bytes) {
            if (p == null) return;
            paths.add(p);
            data.add(() -> bytes);
        }

        public void add(Path p, java.util.function.Supplier<byte[]> bytes) {
            if (p == null) return;
            paths.add(p);
            data.add(bytes);
        }

        public int size() {
            return paths.size();
        }

        /** Makes and writes everything, in order. Not under the lock. */
        public void writeAll(FileStore files) {
            synchronized (files) {
                for (int i = 0; i < paths.size(); i++) {
                    byte[] b;
                    try {
                        b = data.get(i).get();
                    } catch (RuntimeException e) {
                        files.warn.accept("couldn't encode " + paths.get(i) + ": " + e);
                        continue;
                    }
                    files.writeBytes(paths.get(i), b);
                }
            }
        }
    }

    /** Waits before each retry of the move, in ms: about 1.5 s in all. */
    static final long[] MOVE_RETRY_MS = {25, 50, 100, 200, 400, 800};

    /**
     * Writes atomically: a temporary file beside the target, then a move over it. On Windows the move fails while
     * something else has the target open without sharing it, such as a virus scanner or the search indexer, for a
     * moment (seen on Hal's Test Server during a world save, CD-370), so a failed move is tried again a few times
     * before giving up. On giving up, the temporary file is removed and the old file stays as it was.
     */
    public synchronized void writeBytes(Path p, byte[] data) {
        if (p == null) return;
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        try {
            Files.createDirectories(p.getParent());
            Files.write(tmp, data);
        } catch (IOException e) {
            warn.accept("couldn't write " + p + ": " + e.getMessage());
            return;
        }
        IOException last = null;
        for (int attempt = 0; attempt <= MOVE_RETRY_MS.length; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(MOVE_RETRY_MS[attempt - 1]);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                move(tmp, p);
                if (attempt > 0) warn.accept("wrote " + p + " on try " + (attempt + 1) + " (" + last.getMessage() + ")");
                return;
            } catch (IOException e) {
                last = e;
            }
        }
        try {
            Files.deleteIfExists(tmp);
        } catch (IOException ignored) {
            // The next save writes it again.
        }
        warn.accept("couldn't write " + p + " after " + (MOVE_RETRY_MS.length + 1) + " tries: "
            + (last == null ? "interrupted" : last.getMessage()));
    }

    private static void move(Path tmp, Path p) throws IOException {
        try {
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
