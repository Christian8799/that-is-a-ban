package io.github.christian8799.thatsaban;

import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.ProtocolLibrary;
import com.comphenix.protocol.ProtocolManager;
import com.comphenix.protocol.events.ListenerPriority;
import com.comphenix.protocol.events.PacketAdapter;
import com.comphenix.protocol.events.PacketEvent;
import com.comphenix.protocol.wrappers.BlockPosition;
import com.comphenix.protocol.wrappers.ChunkCoordIntPair;
import com.comphenix.protocol.wrappers.WrappedDataValue;
import com.comphenix.protocol.wrappers.WrappedLevelChunkData;
import com.comphenix.protocol.wrappers.WrappedPositionMoveRotation;
import com.comphenix.protocol.wrappers.nbt.NbtBase;
import com.comphenix.protocol.wrappers.nbt.NbtCompound;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.security.SecureRandom;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class AdminSpectatorManager implements Listener {
    private final ThatsABan plugin;
    private final ProtocolManager protocol;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    // Permanent spectators keep a coordinate offset even when they are not observing a target.
    private final Map<UUID, Offset> permanentOffsets = new ConcurrentHashMap<>();
    private final Set<UUID> restoring = ConcurrentHashMap.newKeySet();
    private final Set<UUID> permanent = new HashSet<>();
    private final Map<UUID, PermanentSnapshot> permanentSnapshots = new java.util.HashMap<>();
    private final Map<UUID, PermanentSnapshot> pendingPermanentSnapshots = new java.util.HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final VanishIntegration vanish;
    private boolean vanishFailureLogged;
    private boolean vanishUnavailable;
    private boolean permanentDataSavePending;
    private boolean packetListenerRegistered;

    private record Offset(int x, int z) {}
    private record PermanentSnapshot(GameMode gameMode, boolean allowFlight, boolean flying,
                                     boolean vanishStateKnown, boolean wasVanished) {}
    private record Snapshot(Location location, GameMode gameMode, boolean allowFlight,
                            boolean flying, boolean invulnerable, float flySpeed, float walkSpeed,
                            int viewDistance, int sendViewDistance, UUID spectatorTarget) {}
    private static final class Session {
        private volatile UUID target;
        private final Snapshot snapshot;
        private volatile Offset offset;
        private final boolean vanishMode;
        private final boolean wasVanished;

        private Session(UUID target, Snapshot snapshot, Offset offset,
                        boolean vanishMode, boolean wasVanished) {
            this.target = target;
            this.snapshot = snapshot;
            this.offset = offset;
            this.vanishMode = vanishMode;
            this.wasVanished = wasVanished;
        }

        UUID target() { return target; }
        void setTarget(UUID target) { this.target = target; }
        Snapshot snapshot() { return snapshot; }
        boolean vanishMode() { return vanishMode; }
        boolean wasVanished() { return wasVanished; }
        Offset offset() { return offset; }
        void setOffset(Offset offset) { this.offset = offset; }
    }

    AdminSpectatorManager(ThatsABan plugin, VanishIntegration vanish) {
        this.plugin = plugin;
        this.vanish = vanish;
        if (Bukkit.getPluginManager().getPlugin("ProtocolLib") == null) {
            throw new IllegalStateException("ProtocolLib is missing; admin spectator mode will not be enabled.");
        }
        this.protocol = ProtocolLibrary.getProtocolManager();
        verifyRequiredPacketMappings();
        for (String raw : plugin.getConfig().getStringList("admin-spectator.permanent-players")) {
            try { permanent.add(UUID.fromString(raw)); }
            catch (IllegalArgumentException ex) { plugin.getLogger().warning("Invalid UUID in admin-spectator.permanent-players: " + raw); }
        }
        loadPermanentSnapshots("admin-spectator.permanent-snapshots", permanentSnapshots);
        loadPermanentSnapshots("admin-spectator.pending-permanent-restores", pendingPermanentSnapshots);
        try {
            // Register the external packet hook first. If ProtocolLib is incompatible,
            // no Bukkit event listener or repeating task is left partially installed.
            registerPacketTranslation();
            Bukkit.getPluginManager().registerEvents(this, plugin);
            for (Player player : Bukkit.getOnlinePlayers()) {
                UUID playerId = player.getUniqueId();
                if (hasPendingRestore(playerId) || pendingPermanentSnapshots.containsKey(playerId)) {
                    hideObserverFromAll(player);
                }
                boolean restoredSession = restorePending(player);
                if (!hasPendingRestore(playerId)) {
                    if (!permanent.contains(playerId)) {
                        restorePendingPermanent(player);
                    } else if (!restoredSession) {
                        enforcePermanent(player);
                    }
                }
            }
            // Re-enforce against plugins that bypass the Bukkit game-mode event.
            Bukkit.getScheduler().runTaskTimer(plugin, () -> {
                if (permanentDataSavePending) savePermanentData();
                for (Player player : Bukkit.getOnlinePlayers()) {
                    UUID playerId = player.getUniqueId();
                    if (!hasPendingRestore(playerId) && !permanent.contains(playerId)
                            && !sessions.containsKey(playerId)) {
                        restorePendingPermanent(player);
                    }
                    enforcePermanent(player);
                }
            }, 20L, 20L);
        } catch (LinkageError | RuntimeException ex) {
            org.bukkit.event.HandlerList.unregisterAll(this);
            try {
                protocol.removePacketListeners(plugin);
            } catch (RuntimeException cleanupError) {
                plugin.getLogger().warning("Could not clean up ProtocolLib listeners after failed initialization: "
                        + cleanupError.getClass().getSimpleName());
            }
            throw ex;
        }
    }

    List<String> permanentPlayerNames(String prefix, boolean permanentOnly) {
        String normalizedPrefix = prefix == null ? "" : prefix.toLowerCase(java.util.Locale.ROOT);
        java.util.Set<String> candidates = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (permanentOnly) {
            for (UUID uuid : permanent) {
                String name = Bukkit.getOfflinePlayer(uuid).getName();
                if (name != null && name.toLowerCase(java.util.Locale.ROOT).startsWith(normalizedPrefix)) {
                    candidates.add(name);
                }
            }
        } else {
            for (org.bukkit.OfflinePlayer offlinePlayer : Bukkit.getOfflinePlayers()) {
                String name = offlinePlayer.getName();
                if (name != null && name.toLowerCase(java.util.Locale.ROOT).startsWith(normalizedPrefix)) {
                    candidates.add(name);
                }
            }
        }
        return List.copyOf(candidates);
    }

    boolean isObserving(Player observer) {
        return sessions.containsKey(observer.getUniqueId())
                || hasPendingRestore(observer.getUniqueId());
    }

    Player currentTarget(Player observer) {
        Session session = sessions.get(observer.getUniqueId());
        return session == null ? null : Bukkit.getPlayer(session.target());
    }

    boolean switchTarget(Player observer, Player target) {
        if (observer.equals(target)) return false;
        Session session = sessions.get(observer.getUniqueId());
        if (session != null) return retarget(observer, target, session);
        return permanent.contains(observer.getUniqueId()) && observe(observer, target, false);
    }

    boolean observe(Player observer, Player target, boolean vanishMode) {
        if (observer.equals(target)) return false;
        if (vanishMode && !vanishAvailable()) {
            observer.sendMessage(plugin.messages().chat("Vanish mode requires an installed and compatible SuperVanish plugin."));
            return false;
        }

        UUID observerId = observer.getUniqueId();
        Session active = sessions.get(observerId);
        if (active != null) {
            if (active.vanishMode() != vanishMode) {
                observer.sendMessage(plugin.messages().chat("The observation mode cannot be changed during an active session. "
                        + "End it first with /adminspec off."));
                return false;
            }
            return retarget(observer, target, active);
        }
        if (hasPendingRestore(observerId) && !restorePending(observer)) return false;

        Snapshot snapshot = new Snapshot(observer.getLocation().clone(), observer.getGameMode(),
                observer.getAllowFlight(), observer.isFlying(), observer.isInvulnerable(),
                observer.getFlySpeed(), observer.getWalkSpeed(),
                observer.getViewDistance(), observer.getSendViewDistance(),
                observer.getSpectatorTarget() == null ? null : observer.getSpectatorTarget().getUniqueId());
        // Chunk-aligned offsets preserve local block coordinates while changing absolute client coordinates.
        double targetX = target.getLocation().getX();
        double targetZ = target.getLocation().getZ();
        Offset offset = createOffset(target.getLocation());
        if (Math.abs(targetX - offset.x()) > 29_000_000.0
                || Math.abs(targetZ - offset.z()) > 29_000_000.0) {
            observer.sendMessage(plugin.messages().chat("The target player is too close to the world border. "
                    + "A safe coordinate offset is not possible there."));
            audit("START_OUT_OF_RANGE", observerId, target.getUniqueId());
            return false;
        }
        boolean wasVanished = false;
        if (vanishMode) {
            try {
                wasVanished = vanish.isVanished(observer);
            } catch (LinkageError | RuntimeException ex) {
                markVanishUnavailable(ex);
                observer.sendMessage(plugin.messages().chat("Could not safely read the previous vanish state from SuperVanish. "
                        + "The observation was not started."));
                return false;
            }
        }
        // Persist the pre-observation state before changing the player's position or mode.
        // This also allows recovery after a process crash or plugin/server restart.
        try {
            savePendingRestore(observerId, snapshot, vanishMode, wasVanished);
            Session session = new Session(target.getUniqueId(), snapshot, offset,
                    vanishMode, wasVanished);
            sessions.put(observerId, session);
            // Apply SuperVanish before changing mode or moving so no initial
            // spectator transition can expose the moderator.
            if (vanishMode) vanish.setVanished(observer, true);
            else hideObserverFromAll(observer);
            observer.setGameMode(GameMode.SPECTATOR);
            observer.setAllowFlight(true);
            observer.setFlying(true);
            observer.setInvulnerable(true);
            observer.setViewDistance(4);
            observer.setSendViewDistance(4);
            if (!observer.teleport(target.getLocation())) {
                stop(observer, "Teleport to target player failed");
                return false;
            }
            observer.setSpectatorTarget(target);
            audit("START", observerId, target.getUniqueId());
            return true;
        } catch (LinkageError | RuntimeException ex) {
            plugin.getLogger().severe("Could not start admin spectator mode: " + ex.getMessage());
            if (sessions.containsKey(observerId)) {
                try {
                    stop(observer, "startup error");
                } catch (LinkageError | RuntimeException restoreError) {
                    plugin.getLogger().severe("Restoration after startup error failed: " + restoreError.getMessage());
                }
            }
            return false;
        }
    }

    private boolean retarget(Player observer, Player target, Session session) {
        UUID observerId = observer.getUniqueId();
        synchronized (session) {
            if (sessions.get(observerId) != session) return false;

            // Generate a fresh random coordinate space for every target teleport.
            Offset previousOffset = session.offset();
            Offset nextOffset = createOffset(target.getLocation());
            double clientX = target.getLocation().getX() - nextOffset.x();
            double clientZ = target.getLocation().getZ() - nextOffset.z();
            if (Math.abs(clientX) > 29_000_000.0 || Math.abs(clientZ) > 29_000_000.0) {
                audit("RETARGET_OUT_OF_RANGE", observerId, target.getUniqueId());
                return false;
            }

            boolean teleportAttempted = false;
            try {
                teleportAttempted = true;
                session.setOffset(nextOffset);
                if (!observer.teleport(target.getLocation())) {
                    session.setOffset(previousOffset);
                    Player previousTarget = Bukkit.getPlayer(session.target());
                    if (previousTarget != null) {
                        observer.teleport(previousTarget.getLocation());
                        observer.setSpectatorTarget(previousTarget);
                    } else {
                        stop(observer, "Previous observation target is no longer online");
                    }
                    audit("RETARGET_FAILED", observerId, target.getUniqueId());
                    return false;
                }

                session.setTarget(target.getUniqueId());
                observer.setSpectatorTarget(target);
                audit("RETARGET", observerId, target.getUniqueId());
                return true;
            } catch (LinkageError | RuntimeException ex) {
                // The new offset is retained if the teleport may already have reached the client.
                if (teleportAttempted) {
                    session.setOffset(nextOffset);
                    session.setTarget(target.getUniqueId());
                }
                plugin.getLogger().severe("Admin spectator target switch failed for "
                        + observerId + ": " + ex.getMessage());
                keepObserverHidden(observer);
                audit("RETARGET_FAILED", observerId, target.getUniqueId());
                return false;
            }
        }
    }

    boolean stop(Player observer, String reason) {
        UUID observerId = observer.getUniqueId();
        Session session = sessions.get(observerId);
        if (session == null) return restorePending(observer);

        synchronized (session) {
            // Publish the transition before removing the session so an asynchronous
            // inbound packet cannot slip through unshifted in the tiny hand-off window.
            restoring.add(observerId);
            if (!sessions.remove(observerId, session)) {
                restoring.remove(observerId);
                return false;
            }
            boolean returnTeleportSucceeded = false;
            try {
                if (observer.getGameMode() == GameMode.SPECTATOR) {
                    observer.setSpectatorTarget(null);
                }
                if (!observer.teleport(session.snapshot().location())) {
                    sessions.put(observerId, session);
                    keepObserverHidden(observer);
                    plugin.getLogger().severe("Admin spectator return teleport failed; player remains hidden: " + observerId);
                    audit("STOP_FAILED (" + reason + ")", observerId, session.target());
                    return false;
                }
                returnTeleportSucceeded = true;

                restoreSnapshot(observer, session.snapshot());
                restoreVanishState(observer, session.vanishMode, session.wasVanished);
                finishObserverVisibility(observer, session.vanishMode, session.wasVanished);
                enforcePermanent(observer);
                clearPendingRestore(observerId);
                restorePendingPermanent(observer);
                audit("STOP (" + reason + ")", observerId, session.target());
                return true;
            } catch (LinkageError | RuntimeException ex) {
                // Once the unshifted return teleport succeeded, never reactivate the
                // old coordinate offset. Leave the persisted snapshot as a pending
                // restore so /adminspec off or the next login can retry restoration.
                if (!returnTeleportSucceeded) {
                    sessions.putIfAbsent(observerId, session);
                }
                keepObserverHidden(observer);
                plugin.getLogger().severe("Admin spectator restoration failed for "
                        + observerId + ": " + ex.getMessage());
                audit("STOP_FAILED (" + reason + ")", observerId, session.target());
                return false;
            } finally {
                restoring.remove(observerId);
            }
        }
    }

    boolean addPermanent(UUID uuid) {
        if (permanent.contains(uuid)) return true;
        Player player = Bukkit.getPlayer(uuid);
        PermanentSnapshot previousSnapshot = permanentSnapshots.get(uuid);
        PermanentSnapshot pendingSnapshot = pendingPermanentSnapshots.remove(uuid);
        permanent.add(uuid);
        if (previousSnapshot == null && pendingSnapshot != null) {
            permanentSnapshots.put(uuid, pendingSnapshot);
        } else if (player != null && previousSnapshot == null) {
            permanentSnapshots.put(uuid, capturePermanentSnapshot(player));
        }
        if (!savePermanentData()) {
            permanent.remove(uuid);
            if (previousSnapshot == null) permanentSnapshots.remove(uuid);
            else permanentSnapshots.put(uuid, previousSnapshot);
            if (pendingSnapshot != null) pendingPermanentSnapshots.put(uuid, pendingSnapshot);
            return false;
        }
        if (player != null) enforcePermanent(player);
        audit("PERMANENT_ADD", uuid, uuid);
        return true;
    }

    boolean removePermanent(UUID uuid) {
        if (!permanent.contains(uuid)) return true;
        PermanentSnapshot activeSnapshot = permanentSnapshots.remove(uuid);
        PermanentSnapshot queuedSnapshot = pendingPermanentSnapshots.remove(uuid);
        PermanentSnapshot previousSnapshot = activeSnapshot != null ? activeSnapshot : queuedSnapshot;
        Player player = Bukkit.getPlayer(uuid);
        boolean sessionOwnsState = sessions.containsKey(uuid) || hasPendingRestore(uuid);
        permanent.remove(uuid);
        permanentOffsets.remove(uuid);
        if ((player == null || sessionOwnsState) && previousSnapshot != null) {
            pendingPermanentSnapshots.put(uuid, previousSnapshot);
        }
        if (!savePermanentData()) {
            permanent.add(uuid);
            if (activeSnapshot != null) permanentSnapshots.put(uuid, activeSnapshot);
            if (queuedSnapshot != null) pendingPermanentSnapshots.put(uuid, queuedSnapshot);
            return false;
        }
        if (player != null) {
            restorePermanentSnapshot(player, previousSnapshot, sessionOwnsState);
            if (!sessionOwnsState) player.teleport(player.getLocation().clone());
        } else if (previousSnapshot == null) {
            plugin.getLogger().warning("Removed permanent spectator entry for offline player, but no original state is stored: "
                    + uuid + ". A previously stored spectator game mode therefore cannot be reset automatically.");
        }
        audit("PERMANENT_REMOVE", uuid, uuid);
        return true;
    }

    private boolean savePermanentData() {
        String playersPath = "admin-spectator.permanent-players";
        String snapshotsPath = "admin-spectator.permanent-snapshots";
        String pendingPath = "admin-spectator.pending-permanent-restores";
        Object oldPlayers = plugin.getConfig().get(playersPath);
        Object oldSnapshots = plugin.getConfig().get(snapshotsPath);
        Object oldPending = plugin.getConfig().get(pendingPath);

        plugin.getConfig().set(playersPath,
                permanent.stream().map(UUID::toString).sorted().toList());
        plugin.getConfig().set(snapshotsPath, serializePermanentSnapshots(permanentSnapshots));
        plugin.getConfig().set(pendingPath, serializePermanentSnapshots(pendingPermanentSnapshots));
        try {
            plugin.saveConfig();
            permanentDataSavePending = false;
            return true;
        } catch (RuntimeException ex) {
            plugin.getConfig().set(playersPath, oldPlayers);
            plugin.getConfig().set(snapshotsPath, oldSnapshots);
            plugin.getConfig().set(pendingPath, oldPending);
            plugin.getLogger().severe("Could not save permanent spectator data; the change was rolled back: "
                    + ex.getMessage());
            return false;
        }
    }

    private Map<String, Object> serializePermanentSnapshots(Map<UUID, PermanentSnapshot> snapshots) {
        Map<String, Object> serialized = new java.util.TreeMap<>();
        for (Map.Entry<UUID, PermanentSnapshot> entry : snapshots.entrySet()) {
            PermanentSnapshot snapshot = entry.getValue();
            Map<String, Object> values = new java.util.LinkedHashMap<>();
            values.put("captured", true);
            values.put("game-mode", snapshot.gameMode().name());
            values.put("allow-flight", snapshot.allowFlight());
            values.put("flying", snapshot.flying());
            values.put("vanish-state-known", snapshot.vanishStateKnown());
            values.put("was-vanished", snapshot.wasVanished());
            serialized.put(entry.getKey().toString(), values);
        }
        return serialized;
    }

    private void loadPermanentSnapshots(String path, Map<UUID, PermanentSnapshot> destination) {
        var section = plugin.getConfig().getConfigurationSection(path);
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(key);
                if (!section.getBoolean(key + ".captured", true)) continue;
                GameMode gameMode = GameMode.valueOf(
                        section.getString(key + ".game-mode", "SPECTATOR").toUpperCase(java.util.Locale.ROOT));
                destination.put(uuid, new PermanentSnapshot(
                        gameMode,
                        section.getBoolean(key + ".allow-flight"),
                        section.getBoolean(key + ".flying"),
                        section.getBoolean(key + ".vanish-state-known"),
                        section.getBoolean(key + ".was-vanished")));
            } catch (IllegalArgumentException ex) {
                plugin.getLogger().warning("Invalid stored spectator state for UUID " + key
                        + " in " + path + "; automatic restoration may be incomplete.");
            }
        }
    }

    private PermanentSnapshot capturePermanentSnapshot(Player player) {
        UUID uuid = player.getUniqueId();
        Session active = sessions.get(uuid);
        if (active != null) {
            Snapshot base = active.snapshot();
            boolean known = vanishAvailable();
            boolean wasVanished = false;
            if (known) {
                try {
                    wasVanished = vanish.isVanished(player);
                } catch (LinkageError | RuntimeException ex) {
                    markVanishUnavailable(ex);
                    known = false;
                }
            }
            if (active.vanishMode()) {
                known = true;
                wasVanished = active.wasVanished();
            }
            return new PermanentSnapshot(base.gameMode(), base.allowFlight(), base.flying(), known, wasVanished);
        }

        String pending = pendingRestorePath(uuid);
        if (hasPendingRestore(uuid)) {
            GameMode gameMode;
            try {
                gameMode = GameMode.valueOf(plugin.getConfig().getString(pending + ".game-mode", "SURVIVAL"));
            } catch (IllegalArgumentException ex) {
                gameMode = GameMode.SURVIVAL;
            }
            boolean sessionVanishMode = plugin.getConfig().getBoolean(pending + ".vanish-mode", false);
            boolean known;
            boolean wasVanished;
            if (sessionVanishMode) {
                known = true;
                wasVanished = plugin.getConfig().getBoolean(pending + ".was-vanished", false);
            } else {
                known = vanishAvailable();
                wasVanished = known && readVanishState(player);
                known = known && !vanishUnavailable;
            }
            return new PermanentSnapshot(gameMode,
                    plugin.getConfig().getBoolean(pending + ".allow-flight"),
                    plugin.getConfig().getBoolean(pending + ".flying"),
                    known, wasVanished);
        }

        boolean known = vanishAvailable();
        boolean wasVanished = known && readVanishState(player);
        return new PermanentSnapshot(player.getGameMode(), player.getAllowFlight(),
                player.isFlying(), known && !vanishUnavailable, wasVanished);
    }

    private boolean readVanishState(Player player) {
        if (!vanishAvailable()) return false;
        try {
            return vanish.isVanished(player);
        } catch (LinkageError | RuntimeException ex) {
            markVanishUnavailable(ex);
            return false;
        }
    }

    private void ensurePermanentSnapshot(Player player) {
        UUID uuid = player.getUniqueId();
        if (permanentSnapshots.containsKey(uuid)) return;
        permanentSnapshots.put(uuid, capturePermanentSnapshot(player));
        if (!savePermanentData()) {
            permanentDataSavePending = true;
            plugin.getLogger().warning("Previous state of the permanent spectator account remains in memory until the next successful save: "
                    + uuid);
        }
    }

    private void restorePermanentSnapshot(Player player, PermanentSnapshot snapshot, boolean sessionOwnsState) {
        if (sessionOwnsState) return;
        if (snapshot == null) {
            showObserverToAll(player);
            return;
        }
        try {
            player.setGameMode(snapshot.gameMode());
            player.setAllowFlight(snapshot.allowFlight());
            player.setFlying(snapshot.flying() && snapshot.allowFlight());
            if (player.getGameMode() != snapshot.gameMode()) {
                plugin.getLogger().warning("Original game mode could not be restored after removing the permanent spectator setting "
                        + "could not be restored: " + player.getUniqueId());
            }
        } catch (LinkageError | RuntimeException ex) {
            plugin.getLogger().warning("Player state could not be fully restored after removing the permanent spectator setting "
                    + "could not be fully restored: " + ex.getClass().getSimpleName());
        }
        restorePermanentVisibility(player, snapshot);
    }

    private void restorePermanentVisibility(Player player, PermanentSnapshot snapshot) {
        boolean vanishRestored = false;
        if (snapshot.vanishStateKnown() && vanishAvailable()) {
            try {
                vanish.setVanished(player, snapshot.wasVanished());
                vanishRestored = true;
            } catch (LinkageError | RuntimeException ex) {
                markVanishUnavailable(ex);
            }
        }
        if (snapshot.vanishStateKnown() && snapshot.wasVanished() && !vanishRestored) {
            hideObserverFromAll(player);
        } else {
            showObserverToAll(player);
        }
    }

    private boolean restorePendingPermanent(Player player) {
        UUID uuid = player.getUniqueId();
        PermanentSnapshot snapshot = pendingPermanentSnapshots.get(uuid);
        if (snapshot == null || permanent.contains(uuid)
                || sessions.containsKey(uuid) || hasPendingRestore(uuid)) return false;
        try {
            player.setGameMode(snapshot.gameMode());
            player.setAllowFlight(snapshot.allowFlight());
            player.setFlying(snapshot.flying() && snapshot.allowFlight());
            restorePermanentVisibility(player, snapshot);
            pendingPermanentSnapshots.remove(uuid);
            if (!savePermanentData()) {
                pendingPermanentSnapshots.put(uuid, snapshot);
                return false;
            }
            audit("PERMANENT_RESTORE", uuid, uuid);
            return true;
        } catch (LinkageError | RuntimeException ex) {
            plugin.getLogger().severe("Pending permanent spectator restoration failed for "
                    + uuid + ": " + ex.getClass().getSimpleName());
            return false;
        }
    }

    private boolean vanishAvailable() {
        if (vanish == null || vanishUnavailable) return false;
        try {
            return vanish.isAvailable();
        } catch (LinkageError | RuntimeException ex) {
            markVanishUnavailable(ex);
            return false;
        }
    }

    private void markVanishUnavailable(Throwable error) {
        vanishUnavailable = true;
        if (!vanishFailureLogged) {
            plugin.getLogger().warning("SuperVanish API is unavailable at runtime; using Bukkit player hiding: "
                    + error.getClass().getSimpleName());
            vanishFailureLogged = true;
        }
    }

    private int createOffset(double targetCoordinate) {
        int magnitude = (2000 + random.nextInt(8001)) * 16;
        // Keep the translated client coordinate away from Minecraft's hard
        // +/-30,000,000 coordinate limit when observing near the world border.
        if (targetCoordinate >= 28_500_000.0) return magnitude;
        if (targetCoordinate <= -28_500_000.0) return -magnitude;
        return random.nextBoolean() ? magnitude : -magnitude;
    }

    private Offset createOffset(Location location) {
        return new Offset(createOffset(location.getX()), createOffset(location.getZ()));
    }

    private String pendingRestorePath(UUID uuid) {
        return "admin-spectator.pending-restores." + uuid;
    }

    private boolean hasPendingRestore(UUID uuid) {
        return plugin.getConfig().contains(pendingRestorePath(uuid) + ".world-uuid");
    }

    private void savePendingRestore(UUID uuid, Snapshot snapshot, boolean vanishMode, boolean wasVanished) {
        String path = pendingRestorePath(uuid);
        Location location = snapshot.location();
        World world = location.getWorld();
        if (world == null) throw new IllegalStateException("Cannot save admin spectator state without a world.");
        plugin.getConfig().set(path + ".world-uuid", world.getUID().toString());
        plugin.getConfig().set(path + ".world-name", world.getName());
        plugin.getConfig().set(path + ".x", location.getX());
        plugin.getConfig().set(path + ".y", location.getY());
        plugin.getConfig().set(path + ".z", location.getZ());
        plugin.getConfig().set(path + ".yaw", location.getYaw());
        plugin.getConfig().set(path + ".pitch", location.getPitch());
        plugin.getConfig().set(path + ".game-mode", snapshot.gameMode().name());
        plugin.getConfig().set(path + ".allow-flight", snapshot.allowFlight());
        plugin.getConfig().set(path + ".flying", snapshot.flying());
        plugin.getConfig().set(path + ".invulnerable", snapshot.invulnerable());
        plugin.getConfig().set(path + ".fly-speed", snapshot.flySpeed());
        plugin.getConfig().set(path + ".walk-speed", snapshot.walkSpeed());
        plugin.getConfig().set(path + ".view-distance", snapshot.viewDistance());
        plugin.getConfig().set(path + ".send-view-distance", snapshot.sendViewDistance());
        plugin.getConfig().set(path + ".spectator-target",
                snapshot.spectatorTarget() == null ? null : snapshot.spectatorTarget().toString());
        plugin.getConfig().set(path + ".vanish-mode", vanishMode);
        plugin.getConfig().set(path + ".was-vanished", wasVanished);
        plugin.saveConfig();
    }

    private void clearPendingRestore(UUID uuid) {
        String path = pendingRestorePath(uuid);
        var section = plugin.getConfig().getConfigurationSection(path);
        Map<String, Object> backup = section == null
                ? null : new java.util.HashMap<>(section.getValues(false));

        plugin.getConfig().set(path, null);
        try {
            plugin.saveConfig();
        } catch (RuntimeException ex) {
            // Keep the recovery marker available in memory so /adminspec off can retry.
            if (backup != null) plugin.getConfig().createSection(path, backup);
            throw ex;
        }
    }

    private boolean restorePending(Player player) {
        UUID uuid = player.getUniqueId();
        String path = pendingRestorePath(uuid);
        if (!hasPendingRestore(uuid)) return false;

        try {
            World world = null;
            String worldId = plugin.getConfig().getString(path + ".world-uuid", "");
            try {
                if (!worldId.isBlank()) world = Bukkit.getWorld(UUID.fromString(worldId));
            } catch (IllegalArgumentException ignored) {
                plugin.getLogger().warning("Invalid world UUID in stored spectator restoration: " + uuid);
            }
            if (world == null) {
                String savedWorldName = plugin.getConfig().getString(path + ".world-name", "<unknown>");
                keepObserverHidden(player);
                plugin.getLogger().severe("Stored restoration world is unavailable ("
                        + savedWorldName + "); player remains hidden in spectator mode: " + uuid);
                return false;
            }

            double x = plugin.getConfig().getDouble(path + ".x", Double.NaN);
            double y = plugin.getConfig().getDouble(path + ".y", Double.NaN);
            double z = plugin.getConfig().getDouble(path + ".z", Double.NaN);
            float yaw = (float) plugin.getConfig().getDouble(path + ".yaw");
            float pitch = (float) plugin.getConfig().getDouble(path + ".pitch");
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                throw new IllegalStateException("Stored position contains invalid numbers.");
            }

            Location location = new Location(world, x, y, z, yaw, pitch);
            boolean vanishMode = plugin.getConfig().getBoolean(path + ".vanish-mode", false);
            boolean wasVanished = plugin.getConfig().getBoolean(path + ".was-vanished", false);
            if (vanishMode && vanishAvailable()) {
                try {
                    vanish.setVanished(player, true);
                } catch (LinkageError | RuntimeException ex) {
                    markVanishUnavailable(ex);
                    hideObserverFromAll(player);
                }
            } else {
                hideObserverFromAll(player);
            }
            if (player.getGameMode() == GameMode.SPECTATOR) {
                player.setSpectatorTarget(null);
            }
            if (!player.teleport(location)) {
                keepObserverHidden(player);
                plugin.getLogger().severe("Could not restore stored spectator position; player remains hidden: " + uuid);
                return false;
            }

            GameMode gameMode;
            try {
                gameMode = GameMode.valueOf(plugin.getConfig().getString(path + ".game-mode", "SURVIVAL"));
            } catch (IllegalArgumentException ex) {
                gameMode = GameMode.SURVIVAL;
                plugin.getLogger().warning("Invalid stored game mode; using SURVIVAL for " + uuid);
            }
            Snapshot snapshot = new Snapshot(location, gameMode,
                    plugin.getConfig().getBoolean(path + ".allow-flight"),
                    plugin.getConfig().getBoolean(path + ".flying"),
                    plugin.getConfig().getBoolean(path + ".invulnerable"),
                    (float) plugin.getConfig().getDouble(path + ".fly-speed", 0.1),
                    (float) plugin.getConfig().getDouble(path + ".walk-speed", 0.2),
                    plugin.getConfig().getInt(path + ".view-distance", player.getViewDistance()),
                    plugin.getConfig().getInt(path + ".send-view-distance", player.getSendViewDistance()),
                    parseOptionalUuid(plugin.getConfig().getString(path + ".spectator-target")));
            restoreSnapshot(player, snapshot);
            restoreVanishState(player, vanishMode, wasVanished);
            finishObserverVisibility(player, vanishMode, wasVanished);
            enforcePermanent(player);
            clearPendingRestore(uuid);
            audit("RECOVER", uuid, uuid);
            return true;
        } catch (LinkageError | RuntimeException ex) {
            keepObserverHidden(player);
            plugin.getLogger().severe("Stored admin spectator restoration failed for "
                    + uuid + ": " + ex.getMessage());
            return false;
        }
    }

    private UUID parseOptionalUuid(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            plugin.getLogger().warning("Invalid stored spectator target UUID: " + value);
            return null;
        }
    }

    private void keepObserverHidden(Player observer) {
        try {
            observer.setGameMode(GameMode.SPECTATOR);
            observer.setSpectatorTarget(null);
            observer.setAllowFlight(true);
            observer.setFlying(true);
            hideObserverFromAll(observer);
        } catch (RuntimeException ex) {
            plugin.getLogger().severe("Could not fully apply fail-closed spectator state: " + ex.getMessage());
        }
    }

    private void restoreSnapshot(Player player, Snapshot snapshot) {
        if (player.getGameMode() == GameMode.SPECTATOR) {
            player.setSpectatorTarget(null);
        }
        player.setGameMode(snapshot.gameMode());
        player.setAllowFlight(snapshot.allowFlight());
        player.setFlying(snapshot.flying() && snapshot.allowFlight());
        player.setInvulnerable(snapshot.invulnerable());
        player.setFlySpeed(snapshot.flySpeed());
        player.setWalkSpeed(snapshot.walkSpeed());
        player.setViewDistance(snapshot.viewDistance());
        player.setSendViewDistance(snapshot.sendViewDistance());
        // Restore an earlier spectator camera target when it still exists.
        UUID previousTargetId = snapshot.spectatorTarget();
        if (player.getGameMode() == GameMode.SPECTATOR && previousTargetId != null) {
            org.bukkit.entity.Entity previousTarget = Bukkit.getEntity(previousTargetId);
            if (previousTarget != null) {
                player.setSpectatorTarget(previousTarget);
            }
        }
        // Permanent Spectator wins over the pre-observation game mode.
        enforcePermanent(player);
    }

    private void enforcePermanent(Player player) {
        UUID playerId = player.getUniqueId();
        if (!permanent.contains(playerId)) return;
        ensurePermanentSnapshot(player);
        Offset newOffset = createOffset(player.getLocation());
        Offset previousOffset = permanentOffsets.putIfAbsent(playerId, newOffset);
        if (previousOffset == null && !sessions.containsKey(playerId)) {
            // Force a fresh position/chunk synchronization after the offset becomes active.
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player online = Bukkit.getPlayer(playerId);
                if (online != null && permanent.contains(playerId) && !sessions.containsKey(playerId)) {
                    if (!online.teleport(online.getLocation().clone())) {
                        plugin.getLogger().warning("Could not initialize permanent spectator coordinate offset for " + playerId);
                    }
                }
            });
        }
        if (player.getGameMode() != GameMode.SPECTATOR) player.setGameMode(GameMode.SPECTATOR);
        if (!player.getAllowFlight()) player.setAllowFlight(true);
        if (!player.isFlying()) player.setFlying(true);
        if (vanishAvailable()) {
            try {
                if (!vanish.isVanished(player)) vanish.setVanished(player, true);
                return;
            } catch (LinkageError | RuntimeException ex) {
                markVanishUnavailable(ex);
            }
        }
        hideObserverFromAll(player);
    }

    private void restoreVanishState(Player player, boolean vanishMode, boolean wasVanished) {
        if (!vanishMode || permanent.contains(player.getUniqueId())) return;
        if (vanishAvailable()) {
            try {
                vanish.setVanished(player, wasVanished);
                return;
            } catch (LinkageError | RuntimeException ex) {
                markVanishUnavailable(ex);
            }
        }
        if (wasVanished) hideObserverFromAll(player);
    }

    private void finishObserverVisibility(Player player, boolean vanishMode, boolean wasVanished) {
        if (permanent.contains(player.getUniqueId())) {
            enforcePermanent(player);
        } else if (pendingPermanentSnapshots.containsKey(player.getUniqueId())) {
            hideObserverFromAll(player);
        } else if (vanishMode && wasVanished && !vanishAvailable()) {
            hideObserverFromAll(player);
        } else {
            showObserverToAll(player);
        }
    }

    private void hideObserverFromAll(Player observer) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (!viewer.equals(observer)) viewer.hidePlayer(plugin, observer);
        }
    }

    private void showObserverToAll(Player observer) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (!viewer.equals(observer)) viewer.showPlayer(plugin, observer);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onLogin(PlayerLoginEvent event) {
        Player joining = event.getPlayer();
        UUID joiningId = joining.getUniqueId();

        // Register hides before the joining entity is inserted into the world and
        // before existing clients can receive its first spawn packet.
        if (hasPendingRestore(joiningId) || pendingPermanentSnapshots.containsKey(joiningId)) {
            hideObserverFromAll(joining);
        }
        for (UUID observerId : Set.copyOf(sessions.keySet())) {
            Player observer = Bukkit.getPlayer(observerId);
            if (observer != null && !observer.equals(joining)) {
                joining.hidePlayer(plugin, observer);
            }
        }
        for (UUID permanentId : Set.copyOf(permanent)) {
            Player admin = Bukkit.getPlayer(permanentId);
            if (admin != null && !admin.equals(joining)
                    && !vanishAvailable()) {
                joining.hidePlayer(plugin, admin);
            }
        }
        enforcePermanent(joining);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent event) {
        Player joining = event.getPlayer();

        // Apply visibility synchronously in the join event, before the joining
        // player can receive a post-join world/entity update containing an observer.
        for (UUID observerId : Set.copyOf(sessions.keySet())) {
            Player observer = Bukkit.getPlayer(observerId);
            if (observer != null && !observer.equals(joining)) {
                joining.hidePlayer(plugin, observer);
            }
        }
        for (UUID permanentId : Set.copyOf(permanent)) {
            Player admin = Bukkit.getPlayer(permanentId);
            if (admin != null && !admin.equals(joining)
                    && !vanishAvailable()) {
                joining.hidePlayer(plugin, admin);
            }
        }

        // Recover the observer's saved state first. An offline permanent removal is
        // applied afterwards, so it takes precedence over the snapshot from that session.
        boolean restoredSession = restorePending(joining);
        UUID joiningId = joining.getUniqueId();
        if (!hasPendingRestore(joiningId)) {
            if (!permanent.contains(joiningId)) {
                restorePendingPermanent(joining);
            } else if (!restoredSession) {
                enforcePermanent(joining);
            }
        }
    }

    /**
     * Every teleport creates a fresh client coordinate space. MONITOR runs after
     * other teleport handlers have finalized the destination and before the
     * corresponding position/chunk packets are sent.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        Location destination = event.getTo();
        if (destination == null) return;

        Session session = sessions.get(playerId);
        Offset previous = session != null ? session.offset() : permanentOffsets.get(playerId);
        if (previous == null) return;

        Offset next = createOffset(destination);
        while (next.equals(previous)) next = createOffset(destination);

        if (session != null) {
            synchronized (session) {
                if (sessions.get(playerId) == session) {
                    session.setOffset(next);
                    if (permanentOffsets.containsKey(playerId)) {
                        permanentOffsets.put(playerId, next);
                    }
                }
            }
        } else if (permanentOffsets.get(playerId) == previous) {
            permanentOffsets.put(playerId, next);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onGameMode(PlayerGameModeChangeEvent event) {
        if (permanent.contains(event.getPlayer().getUniqueId()) && event.getNewGameMode() != GameMode.SPECTATOR) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(plugin.messages().chat("Dein Account ist dauerhaft auf Spectator festgelegt."));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player quitter = event.getPlayer();
        // A reconnect starts with a fresh client coordinate space and therefore needs a new offset.
        permanentOffsets.remove(quitter.getUniqueId());

        // A quitting observer cannot be reliably teleported back: Bukkit may reject
        // teleports once the disconnect sequence has started. Do not leave a stale
        // session behind, or the next login would inherit the old hidden state.
        Session own = sessions.get(quitter.getUniqueId());
        if (own != null && sessions.remove(quitter.getUniqueId(), own)) {
            synchronized (own) {
                // Keep the persisted snapshot so the next login can restore the original
                // location and player settings before this account becomes visible.
                if (quitter.getGameMode() == GameMode.SPECTATOR) {
                    quitter.setSpectatorTarget(null);
                }
                audit("ABORT_QUIT_PENDING_RECOVERY", quitter.getUniqueId(), own.target());
            }
        }

        // If the observed player leaves, the observer is still online and can be
        // safely returned to the saved location using the normal fail-closed path.
        for (Map.Entry<UUID, Session> entry : Set.copyOf(sessions.entrySet())) {
            if (entry.getValue().target().equals(quitter.getUniqueId())) {
                Player observer = Bukkit.getPlayer(entry.getKey());
                if (observer != null) stop(observer, "Target player left the server");
            }
        }
    }

    private void translateEntityMetadata(PacketEvent event, int offsetX, int offsetZ) {
        var valuesModifier = event.getPacket().getDataValueCollectionModifier();
        if (valuesModifier.size() == 0) {
            throw new IllegalStateException("Entity metadata does not contain a readable DataValue list.");
        }

        List<WrappedDataValue> values = valuesModifier.read(0);
        for (WrappedDataValue dataValue : values) {
            Object value = dataValue.getValue();
            if (value instanceof BlockPosition position) {
                dataValue.setValue(new BlockPosition(
                        position.getX() - offsetX, position.getY(), position.getZ() - offsetZ));
            } else if (value instanceof Optional<?> optional && optional.isPresent()) {
                Object nested = optional.get();
                if (nested instanceof BlockPosition position) {
                    dataValue.setValue(Optional.of(new BlockPosition(
                            position.getX() - offsetX, position.getY(), position.getZ() - offsetZ)));
                } else if (nested instanceof NbtCompound compound) {
                    translateBlockEntityNbt(compound, offsetX, offsetZ);
                    dataValue.setValue(Optional.of(compound));
                }
            } else if (value instanceof NbtCompound compound) {
                translateBlockEntityNbt(compound, offsetX, offsetZ);
                dataValue.setValue(compound);
            }
        }
        valuesModifier.write(0, values);
    }

    private void translateBlockEntityNbt(NbtCompound tag, int offsetX, int offsetZ) {
        if (tag == null || !tag.containsKey("x") || !tag.containsKey("z")) return;

        // Vanilla BlockEntity identifying data stores x/y/z as integer NBT tags.
        // Shift only the standard identifying coordinates; leave custom block-entity data intact.
        tag.put("x", tag.getInteger("x") - offsetX);
        tag.put("z", tag.getInteger("z") - offsetZ);
    }

    private void translateChunkBlockEntityNbt(PacketEvent event, int offsetX, int offsetZ) {
        var chunkDataModifier = event.getPacket().getLevelChunkData();
        if (chunkDataModifier.size() == 0) {
            throw new IllegalStateException("Chunk packet does not contain a readable ChunkData structure.");
        }

        WrappedLevelChunkData.ChunkData chunkData = chunkDataModifier.read(0);
        for (WrappedLevelChunkData.BlockEntityInfo info : chunkData.getBlockEntityInfo()) {
            NbtCompound tag = info.getAdditionalData();
            if (tag != null) {
                translateBlockEntityNbt(tag, offsetX, offsetZ);
                info.setAdditionalData(tag);
            }
        }
        chunkDataModifier.write(0, chunkData);
    }

    private void translateBlockEntityPacketNbt(PacketEvent event, int offsetX, int offsetZ) {
        var tags = event.getPacket().getNbtModifier();
        if (tags.size() == 0) {
            throw new IllegalStateException("Block entity packet does not contain an NBT tag.");
        }
        NbtBase<?> tag = tags.read(0);
        if (!(tag instanceof NbtCompound compound)) {
            throw new IllegalStateException("Block entity packet does not contain an NBT compound.");
        }
        translateBlockEntityNbt(compound, offsetX, offsetZ);
        tags.write(0, compound);
    }

    private void sanitizeRespawn(PacketEvent event) {
        // Respawn's CommonPlayerSpawnInfo contains Optional<GlobalPos> lastDeathLocation.
        // getOptionalStructures() only matches Optional<InternalStructure>, so inspect
        // the nested structure's actual Optional-typed fields instead.
        var structures = event.getPacket().getStructures();
        for (int index = 0; index < structures.size(); index++) {
            var structure = structures.read(index);
            var optionalFields = structure.getModifier().withType(Optional.class);
            if (optionalFields.size() == 1) {
                optionalFields.write(0, Optional.empty());
                structures.write(index, structure);
                return;
            }
        }
        throw new IllegalStateException("Respawn packet does not contain a unique optional death location in CommonPlayerSpawnInfo.");
    }

    private void translateDoubleCoordinates(PacketEvent event, int offsetX, int offsetZ, int xIndex, int zIndex) {
        var doubles = event.getPacket().getDoubles();
        if (doubles.size() <= Math.max(xIndex, zIndex)) {
            throw new IllegalStateException("Packet does not contain the expected coordinate fields: " + event.getPacketType());
        }
        doubles.write(xIndex, doubles.read(xIndex) - offsetX);
        doubles.write(zIndex, doubles.read(zIndex) - offsetZ);
    }

    private void translateChunkCoordinates(PacketEvent event, int offsetX, int offsetZ) {
        int chunkOffsetX = offsetX / 16;
        int chunkOffsetZ = offsetZ / 16;
        var chunkPairs = event.getPacket().getChunkCoordIntPairs();
        if (chunkPairs.size() > 0) {
            ChunkCoordIntPair pair = chunkPairs.read(0);
            chunkPairs.write(0, new ChunkCoordIntPair(
                    pair.getChunkX() - chunkOffsetX,
                    pair.getChunkZ() - chunkOffsetZ));
            return;
        }

        // Older ProtocolLib mappings expose chunk coordinates as two integer fields.
        var integers = event.getPacket().getIntegers();
        if (integers.size() >= 2) {
            integers.write(0, integers.read(0) - chunkOffsetX);
            integers.write(1, integers.read(1) - chunkOffsetZ);
            return;
        }
        throw new IllegalStateException("Packet does not contain a supported chunk coordinate: " + event.getPacketType());
    }

    private void translateBlockPosition(PacketEvent event, int deltaX, int deltaZ) {
        var positions = event.getPacket().getBlockPositionModifier();
        if (positions.size() == 0) {
            throw new IllegalStateException("Packet does not contain a block position: " + event.getPacketType());
        }
        var pos = positions.read(0);
        positions.write(0, new com.comphenix.protocol.wrappers.BlockPosition(
                pos.getX() + deltaX, pos.getY(), pos.getZ() + deltaZ));
    }

    private void translateVectorCoordinates(PacketEvent event, int offsetX, int offsetZ) {
        var vectors = event.getPacket().getVectors();
        if (vectors.size() == 0) {
            throw new IllegalStateException("Packet does not contain a position vector: " + event.getPacketType());
        }
        Vector position = vectors.read(0);
        vectors.write(0, translated(position, -offsetX, -offsetZ));
    }

    private Vector translated(Vector position, int deltaX, int deltaZ) {
        return new Vector(position.getX() + deltaX, position.getY(), position.getZ() + deltaZ);
    }

    private void translatePositionMoveRotation(PacketEvent event, int offsetX, int offsetZ) {
        var positions = event.getPacket().getPositionMoveRotation();
        if (positions.size() == 0) {
            throw new IllegalStateException("Packet does not contain a position/rotation: " + event.getPacketType());
        }
        WrappedPositionMoveRotation position = positions.read(0);
        position.setPosition(translated(position.getPosition(), -offsetX, -offsetZ));
        positions.write(0, position);
    }

    private void translateRelativePosition(PacketEvent event, int offsetX, int offsetZ) {
        var positions = event.getPacket().getPositionMoveRotation();
        if (positions.size() == 0) {
            throw new IllegalStateException("Relative position packet does not contain a position/rotation.");
        }

        // ClientboundPlayerPositionPacket in 1.21.11 carries a Set<Relative>.
        // Relative X/Z values are deltas from the client's already-shifted position,
        // so only absolute components receive the coordinate offset.
        var setModifiers = event.getPacket().getModifier().withType(Set.class);
        if (setModifiers.size() == 0) {
            throw new IllegalStateException("Relative position packet does not contain relative flags.");
        }
        Set<?> flags = (Set<?>) setModifiers.read(0);
        boolean relativeX = containsRelativeFlag(flags, "X");
        boolean relativeZ = containsRelativeFlag(flags, "Z");

        WrappedPositionMoveRotation position = positions.read(0);
        Vector current = position.getPosition();
        position.setPosition(new Vector(
                relativeX ? current.getX() : current.getX() - offsetX,
                current.getY(),
                relativeZ ? current.getZ() : current.getZ() - offsetZ));
        positions.write(0, position);
    }

    private boolean containsRelativeFlag(Set<?> flags, String expectedName) {
        if (flags == null) throw new IllegalStateException("Relative-Flags sind null.");
        return flags.stream().anyMatch(flag ->
                flag instanceof Enum<?> enumFlag && enumFlag.name().equals(expectedName));
    }

    private void translateEntityPosition(PacketEvent event, int offsetX, int offsetZ) {
        var positions = event.getPacket().getPositionMoveRotation();
        if (positions.size() > 0) {
            WrappedPositionMoveRotation position = positions.read(0);
            position.setPosition(translated(position.getPosition(), -offsetX, -offsetZ));
            positions.write(0, position);
            return;
        }
        // Some newer protocol revisions expose position-sync payloads as vectors.
        var vectors = event.getPacket().getVectors();
        if (vectors.size() > 0) {
            translateVectorCoordinates(event, offsetX, offsetZ);
            return;
        }
        throw new IllegalStateException("Packet does not contain a supported position format: " + event.getPacketType());
    }

    private void translateVehicleMove(PacketEvent event, int offsetX, int offsetZ) {
        var positions = event.getPacket().getPositionMoveRotation();
        if (positions.size() > 0) {
            WrappedPositionMoveRotation position = positions.read(0);
            position.setPosition(translated(position.getPosition(), -offsetX, -offsetZ));
            positions.write(0, position);
            return;
        }
        var vectors = event.getPacket().getVectors();
        if (vectors.size() > 0) {
            translateVectorCoordinates(event, offsetX, offsetZ);
            return;
        }
        var doubles = event.getPacket().getDoubles();
        if (doubles.size() >= 3) {
            translateDoubleCoordinates(event, offsetX, offsetZ, 0, 2);
            return;
        }
        throw new IllegalStateException("Vehicle packet does not contain a supported position format.");
    }

    private void translateUseItemOn(PacketEvent event, int offsetX, int offsetZ) {
        // 1.21.11 UseItemOn contains Hand, BlockPos, face and block-local cursor coordinates.
        // Translate only the absolute BlockPos, not the block-local cursor vector.
        translateBlockPosition(event, offsetX, offsetZ);
    }

    /**
     * Fail closed when ProtocolLib cannot resolve a packet class for this server version.
     * A listener can be registered while some PacketType mappings are unavailable; that
     * would silently leave coordinate-bearing packets unmodified.
     */
    private void verifyRequiredPacketMappings() {
        List<PacketType> required = List.of(
                PacketType.Play.Server.MAP_CHUNK,
                PacketType.Play.Server.UNLOAD_CHUNK,
                PacketType.Play.Server.LIGHT_UPDATE,
                PacketType.Play.Server.VIEW_CENTRE,
                PacketType.Play.Server.MULTI_BLOCK_CHANGE,
                PacketType.Play.Server.BLOCK_CHANGE,
                PacketType.Play.Server.TILE_ENTITY_DATA,
                PacketType.Play.Server.BLOCK_ACTION,
                PacketType.Play.Server.BLOCK_BREAK_ANIMATION,
                PacketType.Play.Server.SPAWN_POSITION,
                PacketType.Play.Server.OPEN_SIGN_EDITOR,
                PacketType.Play.Server.SPAWN_ENTITY,
                PacketType.Play.Server.ENTITY_TELEPORT,
                PacketType.Play.Server.ENTITY_POSITION_SYNC,
                PacketType.Play.Server.ENTITY_METADATA,
                PacketType.Play.Server.POSITION,
                PacketType.Play.Server.EXPLOSION,
                PacketType.Play.Server.RESPAWN,
                PacketType.Play.Server.WORLD_PARTICLES,
                PacketType.Play.Server.CUSTOM_PAYLOAD,
                PacketType.Play.Server.WORLD_EVENT,
                PacketType.Play.Server.NAMED_SOUND_EFFECT,
                PacketType.Play.Server.SET_BORDER_CENTER,
                PacketType.Play.Server.INITIALIZE_BORDER,
                PacketType.Play.Server.VEHICLE_MOVE,
                PacketType.Play.Client.BLOCK_DIG,
                PacketType.Play.Client.TILE_NBT_QUERY,
                PacketType.Play.Client.ENTITY_NBT_QUERY,
                PacketType.Play.Client.USE_ITEM_ON,
                PacketType.Play.Client.PICK_ITEM_FROM_BLOCK,
                PacketType.Play.Client.VEHICLE_MOVE,
                PacketType.Play.Client.JIGSAW_GENERATE,
                PacketType.Play.Client.TEST_INSTANCE_BLOCK_ACTION,
                PacketType.Play.Client.POSITION,
                PacketType.Play.Client.POSITION_LOOK,
                PacketType.Play.Client.SPECTATE
        );
        List<String> unsupported = required.stream()
                .filter(type -> !type.isSupported())
                .map(type -> type.name() + " (" + type.getCurrentVersion() + ")")
                .toList();
        if (!unsupported.isEmpty()) {
            throw new IllegalStateException("ProtocolLib cannot resolve required packet mappings on this server: "
                    + String.join(", ", unsupported));
        }
        plugin.getLogger().info("Admin spectator packet mappings verified: "
                + required.size() + " required packet types available.");
    }

    private void registerPacketTranslation() {
        protocol.addPacketListener(new PacketAdapter(plugin, ListenerPriority.HIGHEST,
                PacketType.Play.Server.MAP_CHUNK,
                PacketType.Play.Server.UNLOAD_CHUNK,
                PacketType.Play.Server.LIGHT_UPDATE,
                PacketType.Play.Server.VIEW_CENTRE,
                PacketType.Play.Server.MULTI_BLOCK_CHANGE,
                PacketType.Play.Server.BLOCK_CHANGE,
                PacketType.Play.Server.TILE_ENTITY_DATA,
                PacketType.Play.Server.BLOCK_ACTION,
                PacketType.Play.Server.BLOCK_BREAK_ANIMATION,
                PacketType.Play.Server.SPAWN_POSITION,
                PacketType.Play.Server.OPEN_SIGN_EDITOR,
                PacketType.Play.Server.SPAWN_ENTITY,
                PacketType.Play.Server.ENTITY_TELEPORT,
                PacketType.Play.Server.ENTITY_POSITION_SYNC,
                PacketType.Play.Server.ENTITY_METADATA,
                PacketType.Play.Server.POSITION,
                PacketType.Play.Server.EXPLOSION,
                PacketType.Play.Server.RESPAWN,
                PacketType.Play.Server.WORLD_PARTICLES,
                PacketType.Play.Server.CUSTOM_PAYLOAD,
                PacketType.Play.Server.CHUNKS_BIOMES,
                PacketType.Play.Server.DEBUG_BLOCK_VALUE,
                PacketType.Play.Server.DEBUG_CHUNK_VALUE,
                PacketType.Play.Server.DEBUG_ENTITY_VALUE,
                PacketType.Play.Server.DEBUG_EVENT,
                PacketType.Play.Server.DEBUG_SAMPLE,
                PacketType.Play.Server.GAME_TEST_HIGHLIGHT_POS,
                PacketType.Play.Server.MOVE_MINECART,
                PacketType.Play.Server.LOOK_AT,
                PacketType.Play.Server.TRACKED_WAYPOINT,
                PacketType.Play.Server.TEST_INSTANCE_BLOCK_STATUS,
                PacketType.Play.Server.WORLD_EVENT,
                PacketType.Play.Server.NAMED_SOUND_EFFECT,
                PacketType.Play.Server.SET_BORDER_CENTER,
                PacketType.Play.Server.INITIALIZE_BORDER,
                PacketType.Play.Server.VEHICLE_MOVE,
                PacketType.Play.Client.BLOCK_DIG,
                PacketType.Play.Client.TILE_NBT_QUERY,
                PacketType.Play.Client.ENTITY_NBT_QUERY,
                PacketType.Play.Client.USE_ITEM_ON,
                PacketType.Play.Client.PICK_ITEM_FROM_BLOCK,
                PacketType.Play.Client.VEHICLE_MOVE,
                PacketType.Play.Client.JIGSAW_GENERATE,
                PacketType.Play.Client.TEST_INSTANCE_BLOCK_ACTION,
                PacketType.Play.Client.POSITION,
                PacketType.Play.Client.POSITION_LOOK,
                PacketType.Play.Client.SPECTATE
                ) {
            @Override
            public void onPacketSending(PacketEvent event) {
                UUID playerId = event.getPlayer().getUniqueId();
                Session session = sessions.get(playerId);
                Offset offset = session != null ? session.offset() : permanentOffsets.get(playerId);
                if (offset == null) return;
                Object lock = session != null ? session : offset;
                synchronized (lock) {
                    if (session != null) {
                        if (sessions.get(playerId) != session) return;
                        offset = session.offset();
                    } else if (sessions.containsKey(playerId) || permanentOffsets.get(playerId) != offset) {
                        return;
                    }
                    try {
                    // ProtocolLib may reuse one outgoing packet instance for multiple recipients.
                    // Clone before changing coordinates so the observer's shifted packet cannot
                    // alter the same packet delivered to nearby players.
                    event.setPacket(event.getPacket().deepClone());
                    PacketType type = event.getPacketType();
                    // These payloads may contain nested or packed world coordinates.
                    // Suppress them for the observer until their full wire layout is transformed.
                    if (type == PacketType.Play.Server.EXPLOSION
                            || type == PacketType.Play.Server.WORLD_PARTICLES
                            || type == PacketType.Play.Server.CUSTOM_PAYLOAD
                            || type == PacketType.Play.Server.CHUNKS_BIOMES
                            || type == PacketType.Play.Server.DEBUG_BLOCK_VALUE
                            || type == PacketType.Play.Server.DEBUG_CHUNK_VALUE
                            || type == PacketType.Play.Server.DEBUG_ENTITY_VALUE
                            || type == PacketType.Play.Server.DEBUG_EVENT
                            || type == PacketType.Play.Server.DEBUG_SAMPLE
                            || type == PacketType.Play.Server.GAME_TEST_HIGHLIGHT_POS
                            || type == PacketType.Play.Server.MOVE_MINECART
                            || type == PacketType.Play.Server.LOOK_AT
                            || type == PacketType.Play.Server.TRACKED_WAYPOINT
                            || type == PacketType.Play.Server.TEST_INSTANCE_BLOCK_STATUS
                            || type == PacketType.Play.Server.SPAWN_POSITION) {
                        // The observer does not need the world's default spawn point while spectating.
                        // ProtocolLib does not expose this packet's position through the block-position modifier.
                        event.setCancelled(true);
                        return;
                    } else if (type == PacketType.Play.Server.MAP_CHUNK) {
                        translateChunkCoordinates(event, offset.x(), offset.z());
                        translateChunkBlockEntityNbt(event, offset.x(), offset.z());
                    } else if (type == PacketType.Play.Server.UNLOAD_CHUNK
                            || type == PacketType.Play.Server.LIGHT_UPDATE
                            || type == PacketType.Play.Server.VIEW_CENTRE) {
                        translateChunkCoordinates(event, offset.x(), offset.z());
                    } else if (type == PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
                        var section = event.getPacket().getSectionPositions().read(0);
                        event.getPacket().getSectionPositions().write(0,
                                new com.comphenix.protocol.wrappers.BlockPosition(
                                        section.getX() - offset.x() / 16,
                                        section.getY(),
                                        section.getZ() - offset.z() / 16));
                    } else if (type == PacketType.Play.Server.TILE_ENTITY_DATA) {
                        translateBlockPosition(event, -offset.x(), -offset.z());
                        translateBlockEntityPacketNbt(event, offset.x(), offset.z());
                    } else if (type == PacketType.Play.Server.BLOCK_CHANGE
                            || type == PacketType.Play.Server.BLOCK_ACTION
                            || type == PacketType.Play.Server.BLOCK_BREAK_ANIMATION
                            || type == PacketType.Play.Server.OPEN_SIGN_EDITOR) {
                        translateBlockPosition(event, -offset.x(), -offset.z());
                    } else if (type == PacketType.Play.Server.SPAWN_ENTITY) {
                        // In 1.21.11 X/Y/Z are three doubles; getVectors() is entity velocity.
                        translateDoubleCoordinates(event, offset.x(), offset.z(), 0, 2);
                    } else if (type == PacketType.Play.Server.ENTITY_TELEPORT
                            || type == PacketType.Play.Server.POSITION) {
                        // Both packet types carry PositionMoveRotation plus relative flags.
                        translateRelativePosition(event, offset.x(), offset.z());
                    } else if (type == PacketType.Play.Server.ENTITY_POSITION_SYNC) {
                        translateEntityPosition(event, offset.x(), offset.z());
                    } else if (type == PacketType.Play.Server.ENTITY_METADATA) {
                        translateEntityMetadata(event, offset.x(), offset.z());
                    } else if (type == PacketType.Play.Server.RESPAWN) {
                        sanitizeRespawn(event);
                    } else if (type == PacketType.Play.Server.VEHICLE_MOVE) {
                        translateVehicleMove(event, offset.x(), offset.z());
                    } else if (type == PacketType.Play.Server.WORLD_EVENT) {
                        translateBlockPosition(event, -offset.x(), -offset.z());
                    } else if (type == PacketType.Play.Server.NAMED_SOUND_EFFECT) {
                        // Sound packet coordinates use fixed-point block coordinates multiplied by eight.
                        var ints = event.getPacket().getIntegers();
                        if (ints.size() < 3) {
                            throw new IllegalStateException("Sound packet does not contain the expected fixed-point coordinates.");
                        }
                        ints.write(0, ints.read(0) - offset.x() * 8);
                        ints.write(2, ints.read(2) - offset.z() * 8);
                    } else if (type == PacketType.Play.Server.SET_BORDER_CENTER) {
                        translateDoubleCoordinates(event, offset.x(), offset.z(), 0, 1);
                    } else if (type == PacketType.Play.Server.INITIALIZE_BORDER) {
                        // The initial world-border packet begins with its X/Z center coordinates.
                        translateDoubleCoordinates(event, offset.x(), offset.z(), 0, 1);
                    }
                    } catch (LinkageError | Exception ex) {
                        plugin.getLogger().warning("Could not transform outgoing admin spectator packet: " + ex.getMessage());
                        event.setCancelled(true);
                    }
                }
            }

            @Override
            public void onPacketReceiving(PacketEvent event) {
                UUID playerId = event.getPlayer().getUniqueId();
                Session session = sessions.get(playerId);
                PacketType incomingType = event.getPacketType();
                if (incomingType == PacketType.Play.Client.SPECTATE) {
                    Player packetObserver = event.getPlayer();
                    boolean adminObservationAllowed = session != null
                            || permanentOffsets.containsKey(playerId)
                            || packetObserver.hasPermission("thatsaban.spectator");
                    // Preserve vanilla spectator selection for players without admin-spectator access.
                    if (!adminObservationAllowed) return;
                    event.setCancelled(true);
                    if (event.getPacket().getUUIDs().size() > 0) {
                        UUID requestedTarget = event.getPacket().getUUIDs().read(0);
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            Player observer = Bukkit.getPlayer(playerId);
                            Player target = Bukkit.getPlayer(requestedTarget);
                            if (observer == null || target == null) return;
                            boolean success = sessions.containsKey(playerId)
                                    ? switchTarget(observer, target)
                                    : observe(observer, target, false);
                            if (!success) observer.sendMessage(AdminSpectatorManager.this.plugin.messages().chat("Could not start or switch admin observation."));
                        });
                    }
                    return;
                }
                Offset offset = session != null ? session.offset() : permanentOffsets.get(playerId);
                if (offset == null) {
                    // Ignore stale shifted input while restoring an unshifted position.
                    if (restoring.contains(playerId)) event.setCancelled(true);
                    return;
                }
                Object lock = session != null ? session : offset;
                synchronized (lock) {
                    if (session != null) {
                        if (sessions.get(playerId) != session) {
                            if (restoring.contains(playerId)) event.setCancelled(true);
                            return;
                        }
                        offset = session.offset();
                    } else if (sessions.containsKey(playerId) || permanentOffsets.get(playerId) != offset) {
                        return;
                    }
                    try {
                    if (incomingType == PacketType.Play.Client.TILE_NBT_QUERY
                            || incomingType == PacketType.Play.Client.ENTITY_NBT_QUERY) {
                        // Prevent a hidden observer from requesting raw block/entity NBT
                        // containing server-side coordinates.
                        event.setCancelled(true);
                        return;
                    }
                    PacketType type = event.getPacketType();
                    if (type == PacketType.Play.Client.USE_ITEM_ON) {
                        translateUseItemOn(event, offset.x(), offset.z());
                        return;
                    }
                    if (type == PacketType.Play.Client.VEHICLE_MOVE) {
                        // translateVehicleMove subtracts its arguments; negate to restore real server coordinates.
                        translateVehicleMove(event, -offset.x(), -offset.z());
                        return;
                    }
                    var modifier = event.getPacket().getBlockPositionModifier();
                    boolean requiresBlockPosition = type == PacketType.Play.Client.BLOCK_DIG
                            || type == PacketType.Play.Client.PICK_ITEM_FROM_BLOCK
                            || type == PacketType.Play.Client.JIGSAW_GENERATE
                            || type == PacketType.Play.Client.TEST_INSTANCE_BLOCK_ACTION;
                    if (requiresBlockPosition && modifier.size() == 0) {
                        throw new IllegalStateException("Position packet does not contain a readable block position: " + type);
                    }
                    if (modifier.size() > 0) {
                        var pos = modifier.read(0);
                        modifier.write(0, new com.comphenix.protocol.wrappers.BlockPosition(
                                pos.getX() + offset.x(), pos.getY(), pos.getZ() + offset.z()));
                    }
                    // The client sends its shifted player coordinates back to the server.
                    if (event.getPacketType() == PacketType.Play.Client.POSITION
                            || event.getPacketType() == PacketType.Play.Client.POSITION_LOOK) {
                        var doubles = event.getPacket().getDoubles();
                        if (doubles.size() < 3) {
                            throw new IllegalStateException("Movement packet does not contain all player coordinates.");
                        }
                        double worldX = doubles.read(0) + offset.x();
                        double worldY = doubles.read(1);
                        double worldZ = doubles.read(2) + offset.z();
                        if (session != null) {
                            Player target = Bukkit.getPlayer(session.target());
                            if (target == null || !target.getWorld().equals(event.getPlayer().getWorld())
                                    || target.getLocation().distanceSquared(new Location(
                                            target.getWorld(), worldX, worldY, worldZ)) > 2500.0) {
                                event.setCancelled(true);
                                return;
                            }
                        }
                        doubles.write(0, worldX);
                        doubles.write(2, worldZ);
                    }
                    } catch (LinkageError | Exception ex) {
                        plugin.getLogger().warning("Could not transform incoming interaction packet: " + ex.getMessage());
                        event.setCancelled(true);
                    }
                }
            }
        });
        packetListenerRegistered = true;
    }

    private void audit(String action, UUID actor, UUID target) {
        plugin.getLogger().info("[AdminSpectatorAudit] " + action + " actor=" + actor + " target=" + target
                + " time=" + System.currentTimeMillis());
    }

    void shutdown() {
        try {
            for (UUID uuid : Set.copyOf(sessions.keySet())) {
                Player player = Bukkit.getPlayer(uuid);
                if (player != null) {
                    try {
                        stop(player, "plugin is disabling");
                    } catch (RuntimeException ex) {
                        plugin.getLogger().severe("Error while stopping admin spectator session for "
                                + uuid + ": " + ex.getMessage());
                    }
                }
            }
        } finally {
            if (packetListenerRegistered) {
                try {
                    protocol.removePacketListeners(plugin);
                } catch (RuntimeException ex) {
                    plugin.getLogger().severe("Could not fully remove ProtocolLib listeners: " + ex.getMessage());
                } finally {
                    packetListenerRegistered = false;
                }
            }
        }
    }
}
