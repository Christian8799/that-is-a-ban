package dev.zeffut.flashbackserver.format;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

public final class FlashbackContainer {
    private static final long MAX_ENTRY_BYTES = 256L * 1024 * 1024;

    public static Writer create(Path file) throws IOException {
        return new Writer(file);
    }

    public static Reader open(Path file) throws IOException {
        return new Reader(file);
    }

    public static final class Writer implements Closeable {
        private final ZipOutputStream zip;

        private Writer(Path file) throws IOException {
            this.zip = new ZipOutputStream(Files.newOutputStream(file));
            // Match the Flashback writer's compression (level 1) — see docs/format/flashback-format.md.
            this.zip.setLevel(Deflater.BEST_SPEED);
        }

        /** Call exactly once per container — a ZIP must not contain a duplicate metadata.json. */
        public void writeMetadata(FlashbackMeta meta) throws IOException {
            putEntry("metadata.json", meta.toJson().getBytes(StandardCharsets.UTF_8));
        }

        public void writeChunk(String name, byte[] data) throws IOException {
            putEntry(name, data);
        }

        /** Writes an additional archive entry while preserving its original name and bytes. */
        public void writeEntry(String name, byte[] data) throws IOException {
            if ("metadata.json".equals(name)) {
                throw new IOException("metadata.json must be written with writeMetadata().");
            }
            putEntry(name, data);
        }

        private void putEntry(String name, byte[] data) throws IOException {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(data);
            zip.closeEntry();
        }

        @Override public void close() throws IOException { zip.close(); }
    }

    public static final class Reader implements Closeable {
        private final ZipFile zip;

        private Reader(Path file) throws IOException {
            this.zip = new ZipFile(file.toFile());
        }

        public Set<String> entryNames() {
            Set<String> names = new LinkedHashSet<>();
            var e = zip.entries();
            while (e.hasMoreElements()) names.add(e.nextElement().getName());
            return names;
        }

        public FlashbackMeta readMetadata() throws IOException {
            return FlashbackMeta.fromJson(new String(read("metadata.json"), StandardCharsets.UTF_8));
        }

        public byte[] readChunk(String name) throws IOException { return read(name); }

        /** Reads an additional archive entry, subject to the same size limit as replay chunks. */
        public byte[] readEntry(String name) throws IOException { return read(name); }

        private byte[] read(String name) throws IOException {
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) throw new IOException("Missing entry: " + name);
            long declaredSize = entry.getSize();
            if (declaredSize < 0 || declaredSize > MAX_ENTRY_BYTES) {
                throw new IOException("Invalid or oversized ZIP entry '" + name + "': " + declaredSize);
            }
            try (InputStream in = zip.getInputStream(entry);
                 ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(declaredSize, 8192L))) {
                byte[] buffer = new byte[8192];
                long total = 0;
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_ENTRY_BYTES) {
                        throw new IOException("ZIP entry exceeds the " + MAX_ENTRY_BYTES + " byte limit: " + name);
                    }
                    out.write(buffer, 0, read);
                }
                return out.toByteArray();
            }
        }

        @Override public void close() throws IOException { zip.close(); }
    }

    private FlashbackContainer() {}
}
