package dev.zeffut.flashbackserver.format;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Structural validator for the Flashback chunk format written by {@link ChunkWriter}. */
public final class ChunkReader {
    private static final int MAX_IDENTIFIER_BYTES = 1024;
    private static final int MAX_REGISTRY_ENTRIES = 65_536;
    private static final int MAX_ACTION_PAYLOAD_BYTES = 256 * 1024 * 1024;

    private ChunkReader() {}

    /**
     * Validates the complete chunk without retaining decoded payloads. Every declared length is
     * checked against the remaining input before any allocation or read.
     */
    public static void validate(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 8) throw new IOException("Chunk is too short.");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        int magic = in.readInt();
        if (magic != ChunkWriter.MAGIC) {
            throw new IOException("Bad Flashback chunk magic: " + Integer.toHexString(magic));
        }

        int count = VarCodec.readVarInt(in);
        if (count < 0 || count > MAX_REGISTRY_ENTRIES || count > in.available()) {
            throw new IOException("Invalid action registry count: " + count);
        }
        List<String> registry = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int length = VarCodec.readVarInt(in);
            if (length <= 0 || length > MAX_IDENTIFIER_BYTES || length > in.available()) {
                throw new IOException("Invalid action identifier length: " + length);
            }
            byte[] identifier = new byte[length];
            in.readFully(identifier);
            registry.add(new String(identifier, StandardCharsets.UTF_8));
        }

        int snapshotSize = in.readInt();
        if (snapshotSize < 0 || snapshotSize > in.available()) {
            throw new IOException("Invalid snapshot size: " + snapshotSize);
        }
        int snapshotOffset = bytes.length - in.available();
        DataInputStream snapshot = new DataInputStream(
                new ByteArrayInputStream(bytes, snapshotOffset, snapshotSize));
        validateActions(snapshot, registry);
        int skipped = in.skipBytes(snapshotSize);
        if (skipped != snapshotSize) throw new IOException("Truncated snapshot block.");
        validateActions(in, registry);
    }

    private static void validateActions(DataInputStream in, List<String> registry) throws IOException {
        while (in.available() > 0) {
            int id = VarCodec.readVarInt(in);
            if (id < 0 || id >= registry.size()) {
                throw new IOException("Action references unknown registry id: " + id);
            }
            int size = in.readInt();
            if (size < 0 || size > MAX_ACTION_PAYLOAD_BYTES || size > in.available()) {
                throw new IOException("Invalid action payload size: " + size);
            }
            int remaining = size;
            while (remaining > 0) {
                int skipped = in.skipBytes(remaining);
                if (skipped <= 0) throw new IOException("Truncated action payload.");
                remaining -= skipped;
            }
        }
    }
}
