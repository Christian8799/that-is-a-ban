package dev.zeffut.flashbackserver.format;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads and rewrites Flashback chunks while preserving their snapshot/stream split.
 * Packet payloads remain opaque to this class; version-specific conversion is performed by
 * the optional replay translator.
 */
public final class FlashbackChunkCodec {
    private static final int MAX_REGISTRY_ENTRIES = 65_536;
    private static final int MAX_IDENTIFIER_BYTES = 1_024;
    private static final int MAX_ACTION_BYTES = 256 * 1024 * 1024;
    private static final int MAX_ACTIONS = 2_000_000;

    public record DecodedChunk(List<ReplayAction> snapshotActions, List<ReplayAction> streamActions) {
        public DecodedChunk {
            snapshotActions = List.copyOf(snapshotActions);
            streamActions = List.copyOf(streamActions);
        }
    }

    private FlashbackChunkCodec() {
    }

    public static DecodedChunk read(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 8) {
            throw new IOException("Flashback chunk is too short.");
        }

        DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes));
        int magic = input.readInt();
        if (magic != 0xD780E884) {
            throw new IOException("Invalid Flashback chunk magic.");
        }

        int registrySize = readVarInt(input);
        if (registrySize < 0 || registrySize > MAX_REGISTRY_ENTRIES) {
            throw new IOException("Invalid Flashback action registry size: " + registrySize);
        }

        List<String> registry = new ArrayList<>(registrySize);
        for (int i = 0; i < registrySize; i++) {
            int length = readVarInt(input);
            if (length <= 0 || length > MAX_IDENTIFIER_BYTES || length > input.available()) {
                throw new IOException("Invalid Flashback action identifier length: " + length);
            }
            byte[] identifier = input.readNBytes(length);
            registry.add(new String(identifier, StandardCharsets.UTF_8));
        }

        if (input.available() < Integer.BYTES) {
            throw new IOException("Missing Flashback snapshot length.");
        }
        int snapshotLength = input.readInt();
        if (snapshotLength < 0 || snapshotLength > input.available()) {
            throw new IOException("Invalid Flashback snapshot length: " + snapshotLength);
        }

        byte[] snapshotBytes = input.readNBytes(snapshotLength);
        if (snapshotBytes.length != snapshotLength) {
            throw new IOException("Truncated Flashback snapshot.");
        }

        List<ReplayAction> snapshot = readActions(
                new DataInputStream(new ByteArrayInputStream(snapshotBytes)), registry);
        List<ReplayAction> stream = readActions(input, registry);
        return new DecodedChunk(snapshot, stream);
    }

    private static List<ReplayAction> readActions(DataInputStream input, List<String> registry)
            throws IOException {
        List<ReplayAction> actions = new ArrayList<>();
        while (input.available() > 0) {
            if (actions.size() >= MAX_ACTIONS) {
                throw new IOException("Flashback chunk contains too many actions.");
            }

            int registryId = readVarInt(input);
            if (registryId < 0 || registryId >= registry.size()) {
                throw new IOException("Flashback action references an unknown registry ID: " + registryId);
            }
            if (input.available() < Integer.BYTES) {
                throw new IOException("Truncated Flashback action length.");
            }

            int payloadLength = input.readInt();
            if (payloadLength < 0 || payloadLength > MAX_ACTION_BYTES || payloadLength > input.available()) {
                throw new IOException("Invalid Flashback action payload length: " + payloadLength);
            }

            byte[] payload = input.readNBytes(payloadLength);
            if (payload.length != payloadLength) {
                throw new IOException("Truncated Flashback action payload.");
            }
            actions.add(new ReplayAction(registry.get(registryId), payload));
        }
        return actions;
    }

    private static int readVarInt(DataInputStream input) throws IOException {
        int value = 0;
        for (int position = 0; position < 5; position++) {
            int current = input.read();
            if (current < 0) {
                throw new IOException("Truncated VarInt.");
            }
            value |= (current & 0x7f) << (position * 7);
            if ((current & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("VarInt is too large.");
    }
}
