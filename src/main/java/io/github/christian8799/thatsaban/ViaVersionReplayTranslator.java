package io.github.christian8799.thatsaban;

import dev.zeffut.flashbackserver.format.FlashbackChunkCodec;
import dev.zeffut.flashbackserver.format.FlashbackContainer;
import dev.zeffut.flashbackserver.format.FlashbackMeta;
import dev.zeffut.flashbackserver.format.ChunkWriter;
import dev.zeffut.flashbackserver.format.ReplayAction;
import dev.zeffut.flashbackserver.format.VarCodec;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Optional, reflection-only integration with ViaVersion.
 *
 * <p>ViaVersion is deliberately not a compile or runtime dependency of That'sABan. When it is
 * installed, its own protocol pipeline is used to convert the recorded server's
 * clientbound packet stream into the protocol version used by the requesting player.
 */
final class ViaVersionReplayTranslator {
    static final int RECORDED_PROTOCOL = 774; // Minecraft 1.21.11
    private static final String GAME_PACKET = "flashback:action/game_packet";
    private static final String CONFIGURATION_PACKET = "flashback:action/configuration_packet";
    private static final Pattern CHUNK_NAME = Pattern.compile("c(\\d+)\\.flashback");

    private final ThatsABan plugin;
    private final ClassLoader viaClassLoader;

    ViaVersionReplayTranslator(ThatsABan plugin) {
        this.plugin = plugin;
        Plugin via = plugin.getServer().getPluginManager().getPlugin("ViaVersion");
        this.viaClassLoader = via != null && via.isEnabled() ? via.getClass().getClassLoader() : null;
    }

    boolean isAvailable() {
        return viaClassLoader != null;
    }

    int clientProtocol(Player player) {
        if (viaClassLoader == null) {
            return -1;
        }
        try {
            ClassLoader loader = viaClassLoader;
            Class<?> viaClass = Class.forName("com.viaversion.viaversion.api.Via", true, loader);
            Object api = callStatic(viaClass, "getAPI");
            Object version = call(api, "getPlayerVersion", new Class<?>[]{UUID.class}, player.getUniqueId());
            return ((Number) version).intValue();
        } catch (Exception | LinkageError exception) {
            plugin.getLogger().warning("Could not read the ViaVersion client protocol: "
                    + exception.getClass().getSimpleName());
            return -1;
        }
    }

    boolean needsTranslation(Path replay, int targetProtocol) throws IOException {
        try (FlashbackContainer.Reader reader = FlashbackContainer.open(replay)) {
            return reader.readMetadata().protocolVersion != targetProtocol;
        }
    }

    Path translate(Path source, int targetProtocol, UUID playerId, String playerName) throws Exception {
        Path directory = plugin.getDataFolder().toPath().resolve("translated-replays");
        Files.createDirectories(directory);
        Path output = Files.createTempFile(directory, "replay-" + playerId + "-", ".flashback");

        boolean success = false;
        try (FlashbackContainer.Reader reader = FlashbackContainer.open(source)) {
            FlashbackMeta metadata = reader.readMetadata();
            if (metadata.protocolVersion != RECORDED_PROTOCOL) {
                throw new IOException("Only replays recorded on Minecraft 1.21.11 can currently be translated.");
            }
            if (targetProtocol == RECORDED_PROTOCOL) {
                throw new IOException("The replay already uses the target protocol.");
            }

            try (ViaSession session = new ViaSession(viaClassLoader, targetProtocol, playerId, playerName);
                 FlashbackContainer.Writer writer = FlashbackContainer.create(output)) {
                metadata.protocolVersion = targetProtocol;
                metadata.versionString = session.targetVersionName();
                writer.writeMetadata(metadata);

                List<String> chunkNames = reader.entryNames().stream()
                        .filter(name -> CHUNK_NAME.matcher(name).matches())
                        .sorted(Comparator.comparingLong(ViaVersionReplayTranslator::chunkNumber))
                        .toList();
                if (chunkNames.isEmpty()) {
                    throw new IOException("The replay archive contains no Flashback chunks.");
                }

                for (String chunkName : chunkNames) {
                    FlashbackChunkCodec.DecodedChunk chunk =
                            FlashbackChunkCodec.read(reader.readChunk(chunkName));
                    List<ReplayAction> snapshot = session.translateActions(chunk.snapshotActions());
                    List<ReplayAction> stream = session.translateActions(chunk.streamActions());
                    writer.writeChunk(chunkName, ChunkWriter.write(snapshot, stream));
                }

                for (String entryName : reader.entryNames()) {
                    if (!"metadata.json".equals(entryName) && !CHUNK_NAME.matcher(entryName).matches()) {
                        writer.writeEntry(entryName, reader.readEntry(entryName));
                    }
                }
            }
            success = true;
            return output;
        } finally {
            if (!success) {
                Files.deleteIfExists(output);
            }
        }
    }

    private static long chunkNumber(String name) {
        Matcher matcher = CHUNK_NAME.matcher(name);
        return matcher.matches() ? Long.parseLong(matcher.group(1)) : Long.MAX_VALUE;
    }

    private static final class ViaSession implements AutoCloseable {
        private final ClassLoader loader;
        private final Object connection;
        private final Object protocolInfo;
        private final Object protocolPipeline;
        private final Object embeddedChannel;
        private final Class<?> byteBufClass;
        private final Class<?> packetWrapperClass;
        private final Class<?> directionClass;
        private final Class<?> stateClass;
        private final Method transformMethod;
        private final Method wrapperCreateMethod;
        private final Method wrapperWriteMethod;
        private final Method wrapperCancelledMethod;
        private final Method unpooledWrappedBuffer;
        private final Method unpooledBuffer;
        private final Method readOutboundMethod;
        private final Method runPendingTasksMethod;
        private final Method flushOutboundMethod;
        private final Method releaseMethod;
        private final Method byteBufReadableBytes;
        private final Method byteBufReaderIndex;
        private final Method byteBufGetBytes;
        private final String targetVersionName;

        ViaSession(ClassLoader viaLoader, int targetProtocol, UUID playerId, String playerName) throws Exception {
            if (viaLoader == null) {
                throw new IOException("ViaVersion is not installed or enabled.");
            }
            loader = viaLoader;

            Class<?> viaClass = Class.forName("com.viaversion.viaversion.api.Via", true, loader);
            Object viaManager = callStatic(viaClass, "getManager");
            Object protocolManager = call(viaManager, "getProtocolManager");

            Class<?> protocolVersionClass =
                    Class.forName("com.viaversion.viaversion.api.protocol.version.ProtocolVersion", true, loader);
            Object sourceVersion = callStatic(protocolVersionClass, "getProtocol",
                    new Class<?>[]{int.class}, RECORDED_PROTOCOL);
            Object clientVersion = callStatic(protocolVersionClass, "getProtocol",
                    new Class<?>[]{int.class}, targetProtocol);
            int resolvedTarget = ((Number) call(clientVersion, "getVersion")).intValue();
            if (resolvedTarget != targetProtocol || resolvedTarget < 0) {
                throw new IOException("ViaVersion does not recognize client protocol " + targetProtocol + ".");
            }
            targetVersionName = String.valueOf(call(clientVersion, "getName"));

            List<?> path = (List<?>) call(protocolManager, "getProtocolPath",
                    new Class<?>[]{protocolVersionClass, protocolVersionClass}, clientVersion, sourceVersion);
            if (path == null || path.isEmpty()) {
                throw new IOException("ViaVersion has no translation path from Minecraft 1.21.11 to "
                        + targetVersionName + ". Update ViaVersion to a build supporting both versions.");
            }

            for (Object pathEntry : path) {
                Object protocol = call(pathEntry, "protocol");
                try {
                    call(protocolManager, "completeMappingDataLoading",
                            new Class<?>[]{Class.class}, protocol.getClass());
                } catch (NoSuchMethodException ignored) {
                    // Older ViaVersion builds may not expose this helper; their protocol pipeline
                    // remains responsible for ensuring mappings are ready.
                }
            }

            byteBufClass = Class.forName("io.netty.buffer.ByteBuf", true, loader);
            Class<?> unpooledClass = Class.forName("io.netty.buffer.Unpooled", true, loader);
            unpooledWrappedBuffer = unpooledClass.getMethod("wrappedBuffer", byte[].class);
            unpooledBuffer = unpooledClass.getMethod("buffer");
            Class<?> channelClass = Class.forName("io.netty.channel.Channel", true, loader);
            Class<?> embeddedClass = Class.forName("io.netty.channel.embedded.EmbeddedChannel", true, loader);
            embeddedChannel = embeddedClass.getConstructor().newInstance();

            Object injector = call(viaManager, "getInjector");
            String encoderName = String.valueOf(call(injector, "getEncoderName"));
            Object channelPipeline = call(embeddedChannel, "pipeline");
            Class<?> channelPipelineClass = Class.forName("io.netty.channel.ChannelPipeline", true, loader);
            Class<?> channelHandlerClass = Class.forName("io.netty.channel.ChannelHandler", true, loader);
            Class<?> outboundHandlerClass =
                    Class.forName("io.netty.channel.ChannelOutboundHandlerAdapter", true, loader);
            Object outboundHandler = outboundHandlerClass.getConstructor().newInstance();
            channelPipelineClass.getMethod("addLast", String.class, channelHandlerClass)
                    .invoke(channelPipeline, encoderName, outboundHandler);

            Class<?> userConnectionClass =
                    Class.forName("com.viaversion.viaversion.api.connection.UserConnection", true, loader);
            Class<?> userConnectionImplClass =
                    Class.forName("com.viaversion.viaversion.connection.UserConnectionImpl", true, loader);
            connection = userConnectionImplClass
                    .getConstructor(channelClass, boolean.class)
                    .newInstance(embeddedChannel, false);

            protocolInfo = call(connection, "getProtocolInfo");
            call(protocolInfo, "setProtocolVersion",
                    new Class<?>[]{protocolVersionClass}, clientVersion);
            call(protocolInfo, "setServerProtocolVersion",
                    new Class<?>[]{protocolVersionClass}, sourceVersion);
            call(protocolInfo, "setUuid", new Class<?>[]{UUID.class}, playerId);
            call(protocolInfo, "setUsername", new Class<?>[]{String.class}, playerName);

            Class<?> pipelineImplClass =
                    Class.forName("com.viaversion.viaversion.protocol.ProtocolPipelineImpl", true, loader);
            protocolPipeline = pipelineImplClass.getConstructor(userConnectionClass).newInstance(connection);

            List<?> baseProtocols = (List<?>) call(protocolManager, "getBaseProtocols",
                    new Class<?>[]{protocolVersionClass, protocolVersionClass}, clientVersion, sourceVersion);
            Class<?> protocolClass =
                    Class.forName("com.viaversion.viaversion.api.protocol.Protocol", true, loader);
            Method addProtocol = protocolPipeline.getClass().getMethod("add", protocolClass);
            for (Object baseProtocol : baseProtocols) {
                addProtocol.invoke(protocolPipeline, baseProtocol);
            }

            List<Object> protocols = new ArrayList<>(path.size());
            for (Object pathEntry : path) {
                protocols.add(call(pathEntry, "protocol"));
            }
            Method addProtocols = protocolPipeline.getClass().getMethod("add", java.util.Collection.class);
            addProtocols.invoke(protocolPipeline, protocols);

            directionClass = Class.forName("com.viaversion.viaversion.api.protocol.packet.Direction", true, loader);
            stateClass = Class.forName("com.viaversion.viaversion.api.protocol.packet.State", true, loader);
            packetWrapperClass =
                    Class.forName("com.viaversion.viaversion.api.protocol.packet.PacketWrapper", true, loader);
            Class<?> userConnectionApiClass =
                    Class.forName("com.viaversion.viaversion.api.connection.UserConnection", true, loader);
            wrapperCreateMethod = packetWrapperClass.getMethod("create",
                    int.class, byteBufClass, userConnectionApiClass);
            wrapperWriteMethod = packetWrapperClass.getMethod("writeToBuffer", byteBufClass);
            wrapperCancelledMethod = packetWrapperClass.getMethod("isCancelled");
            transformMethod = protocolPipeline.getClass().getMethod("transform",
                    directionClass, stateClass, packetWrapperClass);

            readOutboundMethod = embeddedClass.getMethod("readOutbound");
            runPendingTasksMethod = embeddedClass.getMethod("runPendingTasks");
            flushOutboundMethod = embeddedClass.getMethod("flushOutbound");
            Class<?> referenceCountUtil =
                    Class.forName("io.netty.util.ReferenceCountUtil", true, loader);
            releaseMethod = referenceCountUtil.getMethod("release", Object.class);
            byteBufReadableBytes = byteBufClass.getMethod("readableBytes");
            byteBufReaderIndex = byteBufClass.getMethod("readerIndex");
            byteBufGetBytes = byteBufClass.getMethod("getBytes", int.class, byte[].class);

            setState("CONFIGURATION");
        }

        String targetVersionName() {
            return targetVersionName;
        }

        List<ReplayAction> translateActions(List<ReplayAction> actions) throws Exception {
            List<ReplayAction> translated = new ArrayList<>(actions.size());
            for (ReplayAction action : actions) {
                String state;
                if (CONFIGURATION_PACKET.equals(action.identifier())) {
                    state = "CONFIGURATION";
                } else if (GAME_PACKET.equals(action.identifier())) {
                    state = "PLAY";
                } else {
                    translated.add(action);
                    continue;
                }

                setState(state);
                for (byte[] packet : translatePacket(action.payload(), state)) {
                    translated.add(new ReplayAction(action.identifier(), packet));
                }
            }
            return translated;
        }

        private List<byte[]> translatePacket(byte[] packet, String state) throws Exception {
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(packet));
            int packetId = VarCodec.readVarInt(input);
            byte[] body = input.readAllBytes();
            Object inputBuffer = unpooledWrappedBuffer.invoke(null, (Object) body);
            List<byte[]> outputPackets = new ArrayList<>();
            Object wrapper = null;
            Object outputBuffer = null;
            try {
                wrapper = wrapperCreateMethod.invoke(null, packetId, inputBuffer, connection);
                Object direction = Enum.valueOf((Class) directionClass, "CLIENTBOUND");
                Object packetState = Enum.valueOf((Class) stateClass, state);
                try {
                    transformMethod.invoke(protocolPipeline, direction, packetState, wrapper);
                } catch (InvocationTargetException exception) {
                    Throwable cause = exception.getCause();
                    if (cause == null || !cause.getClass().getSimpleName().equals("CancelException")) {
                        throw asException(cause == null ? exception : cause);
                    }
                }

                runPendingTasksMethod.invoke(embeddedChannel);
                flushOutboundMethod.invoke(embeddedChannel);
                drainGeneratedPackets(outputPackets);

                if (!Boolean.TRUE.equals(wrapperCancelledMethod.invoke(wrapper))) {
                    outputBuffer = unpooledBuffer.invoke(null);
                    wrapperWriteMethod.invoke(wrapper, outputBuffer);
                    outputPackets.add(copyBuffer(outputBuffer));
                }
                return outputPackets;
            } finally {
                if (outputBuffer != null) releaseMethod.invoke(null, outputBuffer);
                releaseMethod.invoke(null, inputBuffer);
            }
        }

        private void drainGeneratedPackets(List<byte[]> output) throws Exception {
            while (true) {
                Object packet = readOutboundMethod.invoke(embeddedChannel);
                if (packet == null) {
                    return;
                }
                try {
                    if (byteBufClass.isInstance(packet)) {
                        output.add(copyBuffer(packet));
                    }
                } finally {
                    releaseMethod.invoke(null, packet);
                }
            }
        }

        private byte[] copyBuffer(Object buffer) throws Exception {
            int length = ((Number) byteBufReadableBytes.invoke(buffer)).intValue();
            int offset = ((Number) byteBufReaderIndex.invoke(buffer)).intValue();
            byte[] bytes = new byte[length];
            byteBufGetBytes.invoke(buffer, offset, bytes);
            return bytes;
        }

        private void setState(String state) throws Exception {
            Object value = Enum.valueOf((Class) stateClass, state);
            call(protocolInfo, "setState", new Class<?>[]{stateClass}, value);
        }

        @Override
        public void close() {
            try {
                call(connection, "clearStoredObjects");
            } catch (Exception ignored) {
            }
            try {
                call(embeddedChannel, "finishAndReleaseAll");
            } catch (Exception ignored) {
            }
        }
    }

    private static Object callStatic(Class<?> type, String name) throws Exception {
        return invoke(type.getMethod(name), null);
    }

    private static Object callStatic(Class<?> type, String name, Class<?>[] parameterTypes, Object... args)
            throws Exception {
        return invoke(type.getMethod(name, parameterTypes), null, args);
    }

    private static Object call(Object target, String name) throws Exception {
        return invoke(target.getClass().getMethod(name), target);
    }

    private static Object call(Object target, String name, Class<?>[] parameterTypes, Object... args)
            throws Exception {
        return invoke(target.getClass().getMethod(name, parameterTypes), target, args);
    }

    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException exception) {
            throw asException(exception.getCause() == null ? exception : exception.getCause());
        }
    }

    private static Exception asException(Throwable throwable) {
        if (throwable instanceof Exception exception) {
            return exception;
        }
        if (throwable instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(throwable);
    }
}
