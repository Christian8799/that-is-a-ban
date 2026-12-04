package io.github.christian8799.thatsaban;

import dev.zeffut.flashbackserver.clip.ClipManager;
import dev.zeffut.flashbackserver.version.VersionAdapters;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;

/** Owns player report metadata and the rolling replay buffers used for evidence clips. */
final class ReportManager implements Listener {
    enum Status { CAPTURING, OPEN, FAILED, RESOLVED, DISMISSED }

    /** Reporter identity of reports that an anti-cheat created automatically. */
    static final UUID AUTOMATIC_REPORTER_ID = new UUID(0L, 0L);
    static final String AUTOMATIC_REPORTER_NAME = "GrimAC";

    static final class ReportEntry {
        private final String id;
        private final UUID reporterId;
        private final String reporterName;
        private final UUID targetId;
        private final String targetName;
        private final String reason;
        private final long createdAt;
        private Status status;
        private String replayPath;

        ReportEntry(String id, UUID reporterId, String reporterName, UUID targetId,
                    String targetName, String reason, long createdAt, Status status, String replayPath) {
            this.id = id;
            this.reporterId = reporterId;
            this.reporterName = reporterName;
            this.targetId = targetId;
            this.targetName = targetName;
            this.reason = reason;
            this.createdAt = createdAt;
            this.status = status;
            this.replayPath = replayPath;
        }

        String id() { return id; }
        UUID reporterId() { return reporterId; }
        String reporterName() { return reporterName; }
        UUID targetId() { return targetId; }
        String targetName() { return targetName; }
        String reason() { return reason; }
        long createdAt() { return createdAt; }
        Status status() { return status; }
        String replayPath() { return replayPath; }
    }

    private final ThatsABan plugin;
    private final ClipManager clips;
    private volatile boolean clipCaptureAvailable;
    private final File storageFile;
    private final Map<String, ReportEntry> reports = new LinkedHashMap<>();
    private volatile boolean storageWriteBlocked;
    private boolean permissionWarningLogged;
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Map<String, CompletableFuture<Path>> pendingSaves = new ConcurrentHashMap<>();

    ReportManager(ThatsABan plugin, ClipManager clips) {
        this.plugin = plugin;
        this.clips = clips;
        this.storageFile = new File(plugin.getDataFolder(), "reports.yml");
        load();
    }

    void initialize() {
        scheduleReplayRetention();
        if (!plugin.getConfig().getBoolean("reports.enabled", true)) {
            plugin.getLogger().info("Player reports are disabled in config.yml.");
            return;
        }

        try {
            VersionAdapters.current();
            clipCaptureAvailable = true;
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("Report replay capture is unavailable; reports remain disabled. Cause: "
                    + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            return;
        }

        for (Player player : Bukkit.getOnlinePlayers()) {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> armIfNeeded(player), 1L);
        }
        plugin.getLogger().info("Report system initialized with embedded " + clips.windowSeconds() + "-second Flashback replay buffers.");
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (!plugin.getConfig().getBoolean("reports.enabled", true)) return;
        plugin.getServer().getScheduler().runTaskLater(plugin,
                () -> armIfNeeded(event.getPlayer()), 1L);
    }

    private void armIfNeeded(Player player) {
        if (!player.isOnline() || !clipCaptureAvailable) return;
        try {
            if (clips.isArmed(player)) return;
            if (!clips.arm(player)) {
                plugin.getLogger().warning("Could not enable report clip buffer for " + player.getName() + ".");
            }
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("Report clip buffer for " + player.getName()
                    + " failed: " + ex.getClass().getSimpleName());
        }
    }

    boolean submit(Player reporter, Player target, String reason) {
        if (storageWriteBlocked) {
            reporter.sendMessage(plugin.messages().chat(Component.text("Reports are temporarily disabled due to a storage error. Please notify the staff team.",
                    NamedTextColor.RED)));
            return false;
        }
        if (!plugin.getConfig().getBoolean("reports.enabled", true)) {
            reporter.sendMessage(plugin.messages().chat(Component.text("The report system is disabled.", NamedTextColor.RED)));
            return false;
        }
        if (!clipCaptureAvailable) {
            reporter.sendMessage(plugin.messages().chat(Component.text("Reports are currently unavailable.", NamedTextColor.RED)));
            return false;
        }
        if (reporter.getUniqueId().equals(target.getUniqueId())) {
            reporter.sendMessage(plugin.messages().chat(Component.text("You cannot report yourself.", NamedTextColor.RED)));
            return false;
        }

        int maxLength = Math.max(1,
                Math.min(1000, plugin.getConfig().getInt("reports.max-reason-length", 200)));
        if (reason.isBlank() || reason.length() > maxLength) {
            reporter.sendMessage(plugin.messages().chat(Component.text("The reason must be between 1 and " + maxLength
                    + " characters long.", NamedTextColor.RED)));
            return false;
        }

        try {
            if (!clips.isArmed(target) || !clips.isReady(target)) {
                reporter.sendMessage(plugin.messages().chat(Component.text("The replay buffer has not collected " + clips.windowSeconds() + " seconds yet. Please try again later.",
                        NamedTextColor.RED)));
                return false;
            }
        } catch (RuntimeException | LinkageError ex) {
            reporter.sendMessage(plugin.messages().chat(Component.text("The replay system is currently unavailable.", NamedTextColor.RED)));
            return false;
        }

        long now = System.currentTimeMillis();
        long cooldownMillis = Math.max(0,
                plugin.getConfig().getLong("reports.cooldown-seconds", 60L)) * 1000L;
        Long lastReport = cooldowns.get(reporter.getUniqueId());
        if (lastReport != null && now - lastReport < cooldownMillis) {
            long remaining = Math.max(1, (cooldownMillis - (now - lastReport) + 999) / 1000);
            reporter.sendMessage(plugin.messages().chat(Component.text("Please wait another " + remaining
                    + " seconds before reporting another player.", NamedTextColor.RED)));
            return false;
        }

        ReportEntry entry = createReport(reporter.getUniqueId(), reporter.getName(), reporter, target, reason, now);
        if (entry == null) return false;
        cooldowns.put(reporter.getUniqueId(), now);

        if (!startClip(entry, reporter, target)) return false;

        reporter.sendMessage(plugin.messages().chat(Component.text("Creating report…", NamedTextColor.YELLOW)));
        return true;
    }

    /**
     * Creates a report on behalf of an anti-cheat and starts its evidence clip. Main thread only.
     * Returns false, without any player-visible message, if no clip could be started, for example
     * because the target's replay buffer is not ready yet.
     */
    boolean submitAutomatic(Player target, String reason) {
        if (storageWriteBlocked || !clipCaptureAvailable
                || !plugin.getConfig().getBoolean("reports.enabled", true)) {
            return false;
        }
        try {
            if (!clips.isArmed(target) || !clips.isReady(target)) return false;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
        int maxLength = Math.max(1,
                Math.min(1000, plugin.getConfig().getInt("reports.max-reason-length", 200)));
        String limited = reason.length() > maxLength ? reason.substring(0, maxLength) : reason;
        ReportEntry entry = createReport(AUTOMATIC_REPORTER_ID, AUTOMATIC_REPORTER_NAME, null,
                target, limited, System.currentTimeMillis());
        return entry != null && startClip(entry, null, target);
    }

    /**
     * True if a clip of this player could be saved right now. Safe to call from any thread (it only
     * reads volatile flags and concurrent state); used by anti-cheat integrations that must decide
     * on their own thread.
     */
    boolean canRecord(UUID playerId) {
        if (storageWriteBlocked || !clipCaptureAvailable) return false;
        try {
            return clips.isReady(playerId);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Sends a one-line message to staff with report permissions and to the console. Main thread. */
    void notifyStaffText(String text) {
        broadcastToStaff(Component.text("[Honeypot] ", NamedTextColor.GOLD)
                .append(Component.text(text, NamedTextColor.YELLOW)));
    }

    private boolean isAutomatic(ReportEntry entry) {
        return AUTOMATIC_REPORTER_ID.equals(entry.reporterId);
    }

    /** Persists a new CAPTURING report. Returns null (after telling {@code reporter}) if that failed. */
    private ReportEntry createReport(UUID reporterId, String reporterName, Player reporter,
                                     Player target, String reason, long now) {
        String id;
        do {
            id = UUID.randomUUID().toString().substring(0, 8).toLowerCase(Locale.ROOT);
        } while (reports.containsKey(id));

        final String reportId = id;
        ReportEntry entry = new ReportEntry(reportId, reporterId, reporterName,
                target.getUniqueId(), target.getName(), reason, now, Status.CAPTURING, null);
        reports.put(reportId, entry);
        if (!save()) {
            reports.remove(reportId);
            if (reporter != null) {
                reporter.sendMessage(plugin.messages().chat(Component.text("The report could not be saved permanently. Please notify the staff team.",
                        NamedTextColor.RED)));
            }
            return null;
        }
        return entry;
    }

    /**
     * Starts the asynchronous replay write for a persisted report. {@code reporter} is null for
     * automatic reports. Returns false if the write could not even be started.
     */
    private boolean startClip(ReportEntry entry, Player reporter, Player target) {
        final String reportId = entry.id;
        Path output = plugin.getDataFolder().toPath().resolve("reports")
                .resolve(reportId + "-" + safeFileName(target.getName()) + ".flashback")
                .toAbsolutePath().normalize();
        try {
            Files.createDirectories(output.getParent());
            CompletableFuture<Path> pending = clips.saveClip(target, output);
            pendingSaves.put(reportId, pending);
            pending.whenComplete((path, error) -> {
                try {
                    plugin.getServer().getScheduler().runTask(plugin,
                            () -> finishReport(reportId, reporter, path, error));
                } catch (RuntimeException ignored) {
                    // During shutdown, shutdown() waits for this future and applies its result.
                }
            });
            return true;
        } catch (RuntimeException | IOException ex) {
            entry.status = Status.FAILED;
            save();
            notifyStaffIfWanted(entry);
            if (reporter != null) {
                reporter.sendMessage(plugin.messages().chat(Component.text("The report was created, but the replay could not be started.",
                        NamedTextColor.RED)));
            }
            plugin.getLogger().warning("Replay recording for report " + reportId + " failed: "
                    + ex.getClass().getSimpleName());
            return false;
        }
    }

    private void finishReport(String reportId, Player reporter, Path path, Throwable error) {
        pendingSaves.remove(reportId);
        ReportEntry current = applyResult(reportId, path, error);
        if (current == null) return;
        if (current.status == Status.FAILED) {
            if (reporter != null && reporter.isOnline()) reporter.sendMessage(plugin.messages().chat(Component.text("Report #" + reportId
                    + " was created, but the replay could not be saved. Please notify the staff team.",
                    NamedTextColor.RED)));
        } else if (reporter != null && reporter.isOnline()) {
            reporter.sendMessage(plugin.messages().chat(Component.text("Report #" + reportId
                    + " was created. The staff team has been notified.", NamedTextColor.GREEN)));
        }
        notifyStaffIfWanted(current);
        save();
    }

    private ReportEntry applyResult(String reportId, Path path, Throwable error) {
        ReportEntry current = reports.get(reportId);
        if (current == null || current.status != Status.CAPTURING) return null;
        if (error != null || path == null) {
            current.status = Status.FAILED;
            if (error == null) {
                plugin.getLogger().warning("Replay for report " + reportId
                        + " could not be saved: the embedded replay engine returned no replay path.");
            } else {
                plugin.getLogger().log(Level.WARNING,
                        "Replay for report " + reportId + " could not be saved: " + rootMessage(error), error);
            }
        } else {
            current.status = Status.OPEN;
            current.replayPath = path.toString();
        }
        return current;
    }

    private void awaitPendingSaves() {
        if (pendingSaves.isEmpty()) return;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        for (Map.Entry<String, CompletableFuture<Path>> pending : Map.copyOf(pendingSaves).entrySet()) {
            Path path = null;
            Throwable error = null;
            try {
                long remaining = Math.max(1L, deadline - System.nanoTime());
                path = pending.getValue().get(remaining, TimeUnit.NANOSECONDS);
            } catch (ExecutionException ex) {
                error = ex.getCause() != null ? ex.getCause() : ex;
            } catch (TimeoutException ex) {
                plugin.getLogger().warning("Replay for report " + pending.getKey()
                        + " was still being written at shutdown; it remains marked as capturing.");
                continue;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException ex) {
                error = ex;
            }
            applyResult(pending.getKey(), path, error);
            pendingSaves.remove(pending.getKey());
        }
    }

    private int retentionDays() {
        return Math.max(0, Math.min(3650,
                plugin.getConfig().getInt("reports.replay-retention-days", 0)));
    }

    private void scheduleReplayRetention() {
        // Always schedule: an operator may enable retention later through a config reload.
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::purgeExpiredReplays,
                20L * 30, 20L * 60 * 60 * 6);
    }

    void purgeExpiredReplays() {
        int days = retentionDays();
        if (days <= 0) return;
        try {
            long cutoff = System.currentTimeMillis() - days * 86_400_000L;
            Path directory = plugin.getDataFolder().toPath().resolve("reports").toAbsolutePath().normalize();
            int deleted = 0;
            boolean changed = false;
            for (ReportEntry entry : List.copyOf(reports.values())) {
                if (entry.status == Status.OPEN || entry.status == Status.CAPTURING
                        || entry.createdAt >= cutoff) continue;
                try {
                    if (entry.replayPath != null) {
                        Path file = Path.of(entry.replayPath).toAbsolutePath().normalize();
                        if (file.startsWith(directory)) {
                            if (Files.deleteIfExists(file)) deleted++;
                            entry.replayPath = null;
                            changed = true;
                        }
                    }
                    deleted += deleteInvalidLeftovers(directory, entry.id);
                } catch (IOException | RuntimeException ex) {
                    plugin.getLogger().warning("Could not delete expired replay for report "
                            + entry.id + ": " + ex.getClass().getSimpleName());
                }
            }
            if (changed) save();
            if (deleted > 0) {
                plugin.getLogger().info("Deleted " + deleted + " expired replay file(s) after "
                        + days + " day(s).");
            }
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("Replay retention run failed: " + ex.getClass().getSimpleName());
        }
    }

    private int deleteInvalidLeftovers(Path directory, String reportId) throws IOException {
        if (!Files.isDirectory(directory)) return 0;
        int deleted = 0;
        try (var files = Files.newDirectoryStream(directory, reportId + "-*.flashback.invalid")) {
            for (Path file : files) if (Files.deleteIfExists(file)) deleted++;
        }
        return deleted;
    }

    private void notifyStaffIfWanted(ReportEntry entry) {
        // Automatic reports can be frequent; staff may turn their chat notification off.
        if (isAutomatic(entry) && !plugin.getConfig().getBoolean("grim.notify-staff", true)) return;
        notifyStaff(entry);
    }

    private void notifyStaff(ReportEntry entry) {
        String summary;
        if (isAutomatic(entry)) {
            summary = entry.targetName + " was flagged by " + entry.reporterName + "; "
                    + (entry.status == Status.OPEN
                    ? "a replay clip was saved. "
                    : "the replay clip could not be saved. ");
        } else {
            summary = entry.targetName + " was reported by " + entry.reporterName + ". ";
        }
        Component message = Component.text("[Report #" + entry.id + "] ", NamedTextColor.GOLD)
                .append(Component.text(summary, NamedTextColor.YELLOW))
                .append(Component.text("/reports view " + entry.id, NamedTextColor.AQUA));
        broadcastToStaff(message);
    }

    private void broadcastToStaff(Component message) {
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("thatsaban.reports.notify")
                    || staff.hasPermission("thatsaban.reports")) {
                staff.sendMessage(plugin.messages().chat(message));
            }
        }
        Bukkit.getConsoleSender().sendMessage(message);
    }

    List<ReportEntry> reports() {
        return reports.values().stream()
                .sorted(Comparator.comparingLong(ReportEntry::createdAt).reversed())
                .toList();
    }

    ReportEntry find(String id) {
        return id == null ? null : reports.get(id.toLowerCase(Locale.ROOT));
    }

    boolean setStatus(String id, Status status) {
        if (storageWriteBlocked) return false;
        ReportEntry entry = find(id);
        if (entry == null) return false;
        Status previous = entry.status;
        entry.status = status;
        if (!save()) {
            entry.status = previous;
            return false;
        }
        return true;
    }

    void shutdown() {
        awaitPendingSaves();
        save();
    }

    private void load() {
        if (!storageFile.isFile()) return;
        restrictOwnerOnly(storageFile.toPath());
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(storageFile);
        } catch (IOException | InvalidConfigurationException ex) {
            storageWriteBlocked = true;
            plugin.getLogger().severe("reports.yml is invalid or unreadable. "
                    + "The file remains unchanged; report writes are blocked until manual inspection.");
            return;
        }
        ConfigurationSection section = yaml.getConfigurationSection("reports");
        if (section == null) return;
        for (String id : section.getKeys(false)) {
            ConfigurationSection item = section.getConfigurationSection(id);
            if (item == null) continue;
            try {
                Status storedStatus = Status.valueOf(
                        item.getString("status", "FAILED").toUpperCase(Locale.ROOT));
                if (storedStatus == Status.CAPTURING) storedStatus = Status.FAILED;
                ReportEntry entry = new ReportEntry(
                        id,
                        UUID.fromString(item.getString("reporter-uuid", "")),
                        item.getString("reporter-name", "unknown"),
                        UUID.fromString(item.getString("target-uuid", "")),
                        item.getString("target-name", "unknown"),
                        item.getString("reason", ""),
                        item.getLong("created-at", 0L),
                        storedStatus,
                        item.getString("replay-path"));
                reports.put(id.toLowerCase(Locale.ROOT), entry);
                // Rebuild cooldowns from persisted report timestamps so a restart
                // cannot immediately reset every reporter's cooldown.
                cooldowns.merge(entry.reporterId(), entry.createdAt(), Math::max);
            } catch (IllegalArgumentException ex) {
                plugin.getLogger().warning("Invalid report entry in reports.yml: " + id);
            }
        }
    }

    private boolean save() {
        if (storageWriteBlocked) {
            return false;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        for (ReportEntry entry : reports.values()) {
            String base = "reports." + entry.id();
            yaml.set(base + ".reporter-uuid", entry.reporterId().toString());
            yaml.set(base + ".reporter-name", entry.reporterName());
            yaml.set(base + ".target-uuid", entry.targetId().toString());
            yaml.set(base + ".target-name", entry.targetName());
            yaml.set(base + ".reason", entry.reason());
            yaml.set(base + ".created-at", entry.createdAt());
            yaml.set(base + ".status", entry.status().name());
            yaml.set(base + ".replay-path", entry.replayPath());
        }
        Path temporaryFile = null;
        try {
            Path parent = storageFile.toPath().toAbsolutePath().getParent();
            if (parent == null) {
                throw new IOException("Report directory is unavailable.");
            }
            Files.createDirectories(parent);
            temporaryFile = Files.createTempFile(parent, "reports.yml.tmp-", ".yml");
            yaml.save(temporaryFile.toFile());
            restrictOwnerOnly(temporaryFile);
            try {
                Files.move(temporaryFile, storageFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporaryFile, storageFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException ex) {
            storageWriteBlocked = true;
            plugin.getLogger().severe("Could not safely save reports.yml: "
                    + ex.getClass().getSimpleName() + ". Further report writes are blocked.");
            return false;
        } finally {
            if (temporaryFile != null) {
                try {
                    Files.deleteIfExists(temporaryFile);
                } catch (IOException ignored) {
                    // A leftover temporary file is harmless and is never treated as the active report store.
                }
            }
        }
    }

    /**
     * Best effort: restricts a file to its owner where the file system supports POSIX permissions.
     * Windows, FAT/NTFS mounts and some container volumes do not; that must never disable reports.
     */
    private boolean restrictOwnerOnly(Path path) {
        Set<PosixFilePermission> permissions = EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        try {
            Files.setPosixFilePermissions(path, permissions);
            return true;
        } catch (UnsupportedOperationException | IOException | SecurityException ex) {
            if (!permissionWarningLogged) {
                permissionWarningLogged = true;
                plugin.getLogger().warning("Could not restrict file permissions to the owner ("
                        + path.getFileName() + "). This file system does not support it; "
                        + "restrict access to the plugin folder manually.");
            }
            return false;
        }
    }

    private static String safeFileName(String value) {
        return value.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return current.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
    }
}
