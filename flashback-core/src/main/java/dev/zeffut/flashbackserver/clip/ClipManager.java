package dev.zeffut.flashbackserver.clip;

import dev.zeffut.flashbackserver.api.ClipService;
import dev.zeffut.flashbackserver.capture.PacketCapture;
import dev.zeffut.flashbackserver.capture.PacketSink;
import dev.zeffut.flashbackserver.format.ReplayAction;
import dev.zeffut.flashbackserver.platform.PlatformScheduler;
import dev.zeffut.flashbackserver.record.ReplayFiles;
import dev.zeffut.flashbackserver.record.TickClock;
import dev.zeffut.flashbackserver.snapshot.SnapshotBuilder;
import dev.zeffut.flashbackserver.version.VersionAdapters;
import dev.zeffut.flashbackserver.record.EntityPositionTracker;
import dev.zeffut.flashbackserver.version.VersionAdapter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ClipManager implements Listener, ClipService {
    private final Plugin plugin;
    private final Path outputDir;
    private final int windowSeconds;
    private final long maxSegmentBytes;
    private static final int MAX_CONSECUTIVE_SNAPSHOT_FAILURES = 10;
    private static final int SNAPSHOT_RETRY_DELAY_TICKS = 20;
    private final ConcurrentHashMap<UUID, Armed> armed = new ConcurrentHashMap<>();

    private record Armed(
            ClipBuffer buffer,
            TickClock clock,
            PacketSink sink,
            AtomicReference<List<ReplayAction>> cachedConfig,
            AtomicBoolean snapshotBuilding,
            AtomicInteger snapshotFailures,
            AtomicInteger retryDelayTicks,
            AtomicBoolean captureInstalled,
            VersionAdapter adapter,
            EntityPositionTracker positions) {}

    public ClipManager(Plugin plugin, Path outputDir, int windowSeconds) {
        this(plugin, outputDir, windowSeconds, ClipBuffer.DEFAULT_MAX_SEGMENT_BYTES * 2);
    }

    public ClipManager(Plugin plugin, Path outputDir, int windowSeconds, long maxBufferBytesPerPlayer) {
        this.plugin = plugin;
        this.outputDir = outputDir;
        this.windowSeconds = Math.max(1, Math.min(600, windowSeconds));
        this.maxSegmentBytes = Math.max(1L, maxBufferBytesPerPlayer / 2);
    }

    /** Arms a rolling clip buffer for the player. Returns false if already armed. */
    @Override
    public boolean arm(Player player) {
        UUID id = player.getUniqueId();
        ClipBuffer buffer = new ClipBuffer(windowSeconds, maxSegmentBytes);
        TickClock clock = new TickClock(plugin, player);
        VersionAdapter adapter = VersionAdapters.current();
        EntityPositionTracker positions = new EntityPositionTracker();
        PacketSink sink = (p, packet) -> {
            if (packet.rawBytes() != null) buffer.onPacket(packet.rawBytes());
        };
        Armed entry = new Armed(buffer, clock, sink, new AtomicReference<>(null),
                new AtomicBoolean(true), new AtomicInteger(0), new AtomicInteger(0), new AtomicBoolean(false), adapter, positions);
        if (armed.putIfAbsent(id, entry) != null) return false;

        try {
            CompletableFuture<Void> installed = PacketCapture.injectRaw(player, sink);
            if (installed.isCompletedExceptionally()) {
                armed.remove(id, entry);
                warnCaptureFailed(player, installed);
                return false;
            }
            clock.start(() -> onTick(player, entry));
            installed.whenComplete((ok, error) -> {
                if (error != null) {
                    if (armed.remove(id, entry)) clock.stop();
                    warnCaptureFailed(player, installed);
                } else {
                    entry.captureInstalled().set(true);
                }
            });
            scheduleSnapshot(player, entry);
            return true;
        } catch (RuntimeException e) {
            armed.remove(id, entry);
            try {
                clock.stop();
                PacketCapture.ejectRaw(player, sink);
            } catch (RuntimeException ignored) {
                // player/channel may already be gone
            }
            throw e;
        }
    }

    private void warnCaptureFailed(Player player, CompletableFuture<Void> installed) {
        String reason;
        try {
            installed.join();
            reason = "unknown";
        } catch (RuntimeException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            reason = cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
        plugin.getLogger().warning("Replay capture could not be started for " + player.getName()
                + " (" + reason + ").");
    }

    private void onTick(Player player, Armed a) {
        try {
            try {
                byte[] movement = a.positions().payload(a.adapter().dimensionKey(player),
                        a.adapter().visibleEntityPositions(player));
                if (movement != null) {
                    a.buffer().onAction(new ReplayAction(EntityPositionTracker.MOVE_ENTITIES_ACTION, movement));
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Entity movement capture failed for " + player.getName()
                        + ": " + e.getClass().getSimpleName());
            }

            if (a.buffer().onTick()) {
                plugin.getLogger().warning("Replay buffer for " + player.getName()
                        + " exceeded its limits because keyframes could not be refreshed; it was reset.");
            }
            if (a.retryDelayTicks().get() > 0) {
                a.retryDelayTicks().decrementAndGet();
                return;
            }
            if ((a.cachedConfig().get() == null || a.buffer().needsKeyframe())
                    && a.snapshotBuilding().compareAndSet(false, true)) {
                scheduleSnapshot(player, a);
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            plugin.getLogger().warning("Replay tick failed for " + player.getName() + ": "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void scheduleSnapshot(Player player, Armed a) {
        try {
            player.getScheduler().run(plugin, task -> buildSnapshot(player, a),
                    () -> a.snapshotBuilding().set(false));
        } catch (RuntimeException e) {
            a.snapshotBuilding().set(false);
            throw e;
        }
    }

    private void buildSnapshot(Player player, Armed a) {
        try {
            if (a.cachedConfig().get() == null) {
                a.cachedConfig().set(SnapshotBuilder.configActions(player));
            }
            a.buffer().setKeyframe(SnapshotBuilder.dynamicActions(player));
            a.snapshotFailures().set(0);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            int failures = a.snapshotFailures().incrementAndGet();
            a.retryDelayTicks().set(SNAPSHOT_RETRY_DELAY_TICKS);
            plugin.getLogger().warning("Replay snapshot failed for " + player.getName() + " (attempt "
                    + failures + "/" + MAX_CONSECUTIVE_SNAPSHOT_FAILURES + "): "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
            if (failures >= MAX_CONSECUTIVE_SNAPSHOT_FAILURES) {
                plugin.getLogger().warning("Disabling replay capture for " + player.getName()
                        + " after repeated snapshot failures.");
                disarmEntry(player, a);
            }
        } finally {
            a.snapshotBuilding().set(false);
        }
    }

    /** Disarms (stops buffering). Returns false if not armed. */
    @Override
    public boolean disarm(Player player) {
        Armed a = armed.remove(player.getUniqueId());
        if (a == null) return false;
        release(player, a);
        return true;
    }

    private boolean disarmEntry(Player player, Armed a) {
        if (!armed.remove(player.getUniqueId(), a)) return false;
        release(player, a);
        return true;
    }

    private void release(Player player, Armed a) {
        try {
            PacketCapture.ejectRaw(player, a.sink());
        } catch (RuntimeException ignored) {
            // The player connection may already have been torn down.
        } finally {
            a.clock().stop();
        }
    }

    @Override
    public boolean isArmed(Player player) { return armed.containsKey(player.getUniqueId()); }

    public int windowSeconds() { return windowSeconds; }

    /** Returns true only after capture is installed and the configured evidence window is buffered. */
    public boolean isReady(Player player) {
        return isReady(player.getUniqueId());
    }

    /**
     * Same as {@link #isReady(Player)} for callers that only hold a UUID, for example anti-cheat
     * integrations running on netty threads. Reads concurrent state only.
     */
    public boolean isReady(UUID playerId) {
        Armed entry = armed.get(playerId);
        return entry != null
                && entry.captureInstalled().get()
                && entry.cachedConfig().get() != null
                && entry.buffer().clipTickCount() >= windowSeconds * 20;
    }

    /**
     * Disarms every rolling buffer and ejects capture handlers. Used on plugin disable.
     * Returns how many buffers were disarmed (clips are discarded, not saved).
     */
    public int disarmAll() {
        int disarmed = 0;
        for (UUID id : armed.keySet()) {
            Armed a = armed.remove(id);
            if (a == null) continue;
            Player player = plugin.getServer().getPlayer(id);
            if (player != null) {
                try {
                    PacketCapture.ejectRaw(player, a.sink());
                } catch (RuntimeException ignored) {
                    // player/channel may already be gone
                }
            }
            a.clock().stop();
            disarmed++;
        }
        return disarmed;
    }

    /** Writes the player's current clip window to disk async. Future completes with the path (null if not armed). */
    @Override
    public CompletableFuture<Path> saveClip(Player player) {
        return saveClip(player, null);
    }

    @Override
    public CompletableFuture<Path> saveClip(Player player, Path outputFile) {
        Armed a = armed.get(player.getUniqueId());
        CompletableFuture<Path> future = new CompletableFuture<>();
        if (a == null || !a.captureInstalled().get()) { future.complete(null); return future; }

        List<ReplayAction> config = a.cachedConfig().get();
        if (config == null) {
            // Region task hasn't run yet — clip would be non-renderable; skip gracefully.
            plugin.getLogger().warning("Clip not ready yet for " + player.getName());
            future.complete(null);
            return future;
        }

        // Capture snapshot keyframe + stream + tick count atomically (one lock) so a concurrent
        // keyframe rotation can't misalign them.
        ClipBuffer.ClipData clip = a.buffer().captureClip();
        List<ReplayAction> snapshot = new ArrayList<>(config);
        snapshot.addAll(clip.snapshot());
        if (clip.snapshot().isEmpty()) {
            plugin.getLogger().warning("Clip not ready yet for " + player.getName() + " (no keyframe).");
            future.complete(null);
            return future;
        }
        List<ReplayAction> stream = clip.stream();
        int ticks = clip.tickCount();
        int protocolVersion = a.adapter().protocolVersion();
        int dataVersion = a.adapter().dataVersion();
        String name = player.getName();
        Path out;
        try {
            out = outputFile == null
                    ? ReplayFiles.reserveUnique(outputDir, name + "-clip", ".flashback", 1)
                    : ReplayFiles.resolveOutput(plugin, outputFile);
        } catch (java.io.IOException e) {
            future.completeExceptionally(e);
            return future;
        }
        try {
            PlatformScheduler.async(plugin, () -> {
                try {
                    ReplayFiles.write(out, name, protocolVersion, dataVersion, snapshot, stream, ticks);
                    try {
                        ReplayFiles.validate(out);
                    } catch (Throwable invalid) {
                        Path quarantined = out.resolveSibling(out.getFileName() + ".invalid");
                        try {
                            Files.move(out, quarantined, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        } catch (java.io.IOException moveFailure) {
                            invalid.addSuppressed(moveFailure);
                        }
                        throw invalid;
                    }
                    plugin.getLogger().info("Saved and structurally validated clip: " + out);
                    future.complete(out);
                } catch (Throwable e) {
                    if (outputFile == null) {
                        try { Files.deleteIfExists(out); } catch (java.io.IOException ignored) {}
                    }
                    plugin.getLogger().warning("Failed to write clip: " + e.getClass().getSimpleName()
                            + ": " + e.getMessage());
                    future.completeExceptionally(e);
                    if (e instanceof VirtualMachineError vme) throw vme;
                }
            });
        } catch (RuntimeException e) {
            if (outputFile == null) {
                try { Files.deleteIfExists(out); } catch (java.io.IOException ignored) {}
            }
            future.completeExceptionally(e);
        }
        return future;
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        Armed entry = armed.get(player.getUniqueId());
        if (entry == null) return;
        player.getScheduler().run(plugin, task -> {
            entry.positions().reset();
            entry.buffer().setKeyframe(SnapshotBuilder.dynamicActions(player));
        }, null);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (isArmed(player)) {
            disarm(player);
        }
    }
}
