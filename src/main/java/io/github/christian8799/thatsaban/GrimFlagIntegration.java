package io.github.christian8799.thatsaban;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Starts an evidence clip when GrimAC flags a player, optionally through a honeypot cycle.
 *
 * <p><b>Honeypot mode</b> ({@code grim.honeypot.enabled}): the first eligible flag of a player starts
 * an observation. For {@code observe-seconds} every Grim flag of that player is cancelled, suppressing Grim's
 * normal handling of those flags (including flag-triggered setbacks and punishments) so the clip
 * can capture the behavior. Independent corrections that do not originate from a flag may still occur. When the time is up
 * (or the player leaves) the clip is saved as a report, Grim enforces normally again, and the
 * honeypot stays disarmed for that player for {@code rearm-hours}. In this mode the handler
 * <em>does</em> cancel flags; outside an observation it never changes Grim's decision.
 *
 * <p><b>Immediate mode</b> (honeypot off): the clip is saved right at the flag; the handler only
 * observes.
 *
 * <p>The connection to GrimAC is made reflectively against Grim's public API, so That'sABan
 * compiles and runs without GrimAC and without any GrimAPI dependency. Grim calls the handler on
 * its own netty threads: the handler only applies {@link GrimFlagPolicy} and hands accepted flags
 * to the main thread. It preserves Grim's incoming cancellation state unless an active honeypot observation must suppress the flag.
 *
 * <p>Grim fires the event before it applies its punishment, and the main-thread task queued here
 * runs before the punishment command that Grim schedules afterwards, so the clip is taken even
 * when the player is kicked or banned for this very flag.
 */
final class GrimFlagIntegration implements Listener {
    private static final String GRIM_PLUGIN = "GrimAC";
    private static final String API = "ac.grim.grimac.api.";

    private final ThatsABan plugin;
    private final ReportManager reports;
    private final GrimFlagPolicy policy = new GrimFlagPolicy();
    private final GrimHoneypot honeypot = new GrimHoneypot();
    private final AtomicInteger errors = new AtomicInteger();
    /** Monotonic milliseconds; replaceable in tests. */
    private LongSupplier clock = () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    private boolean warnedObserveClamp;

    private volatile boolean registered;
    private volatile boolean shuttingDown;
    private Object eventBus;
    private Object grimPluginHandle;
    private Method unregisterAll;
    private boolean unregisterWithHandle;
    private Method userUniqueId;
    private Method checkName;
    private Method checkViolations;

    GrimFlagIntegration(ThatsABan plugin, ReportManager reports) {
        this.plugin = plugin;
        this.reports = reports;
        // Bound memory for players whose re-arm period has elapsed, even if no new observations
        // are started for a long time.
        plugin.getServer().getScheduler().runTaskTimer(plugin,
                () -> honeypot.purgeExpired(clock.getAsLong()), 1200L, 1200L);
        reload();
    }

    /** Re-reads the {@code grim:} section; also registers with Grim if it was just enabled. */
    void reload() {
        var config = plugin.getConfig();
        boolean wasHoneypotEnabled = honeypot.settings().enabled();
        boolean enabled = config.getBoolean("grim.enabled", false) && config.getBoolean("reports.enabled", true);
        policy.update(new GrimFlagPolicy.Settings(
                enabled,
                Math.max(0.0, config.getDouble("grim.min-violations", 1.0)),
                Math.max(0L, config.getLong("grim.cooldown-seconds", 60L)) * 1000L,
                Math.max(0, config.getInt("grim.max-clips-per-hour", 60)),
                GrimFlagPolicy.normalizeCheckNames(config.getStringList("grim.ignored-checks"))));
        // The clip holds between one and two windows of history, so an observation longer than the
        // window would not fit into it.
        int window = Math.max(1, Math.min(600, config.getInt("reports.clip-window-seconds", 60)));
        int observe = Math.max(5, Math.min(600, config.getInt("grim.honeypot.observe-seconds", 60)));
        if (observe > window) {
            if (!warnedObserveClamp) {
                warnedObserveClamp = true;
                plugin.getLogger().warning("grim.honeypot.observe-seconds (" + observe
                        + ") is longer than reports.clip-window-seconds (" + window
                        + "); using " + window + " seconds so the whole observation fits into the clip.");
            }
            observe = window;
        }
        long rearmHours = Math.max(0L, Math.min(720L, config.getLong("grim.honeypot.rearm-hours", 3L)));
        GrimHoneypot.Settings nextHoneypotSettings = new GrimHoneypot.Settings(
                enabled && config.getBoolean("grim.honeypot.enabled", false),
                observe * 1000L,
                rearmHours * 3_600_000L,
                Math.max(0, config.getInt("grim.max-clips-per-hour", 60)));
        honeypot.update(nextHoneypotSettings);
        if (wasHoneypotEnabled && !nextHoneypotSettings.enabled()) {
            // Disabling the feature must immediately hand control back to Grim, not leave a
            // previously suppressed player in an observation until its old timer expires.
            for (UUID id : honeypot.observingPlayers()) {
                finishObservation(id, plugin.getServer().getPlayer(id), "honeypot disabled by configuration");
            }
        }
        if (enabled && !registered) {
            register();
        }
    }

    /** Test hook. */
    void setClockForTests(LongSupplier clock) {
        this.clock = clock;
    }

    /** Subscribes to Grim's flag channel. Returns false if GrimAC is missing or incompatible. */
    boolean register() {
        if (registered || !policy.settings().enabled()) {
            return registered;
        }
        Plugin grim = plugin.getServer().getPluginManager().getPlugin(GRIM_PLUGIN);
        if (grim == null || !grim.isEnabled()) {
            return false;
        }
        try {
            ClassLoader loader = grim.getClass().getClassLoader();
            Class<?> provider = Class.forName(API + "GrimAPIProvider", true, loader);
            Class<?> apiType = Class.forName(API + "GrimAbstractAPI", true, loader);
            Class<?> busType = Class.forName(API + "event.EventBus", true, loader);
            Class<?> flagType = Class.forName(API + "event.events.FlagEvent", true, loader);
            Class<?> channelType = Class.forName(API + "event.events.FlagEvent$Channel", true, loader);
            Class<?> handlerType = Class.forName(API + "event.events.FlagEvent$SupplierHandler", true, loader);
            Class<?> grimPluginType = Class.forName(API + "plugin.GrimPlugin", true, loader);

            Object api = provider.getMethod("get").invoke(null);
            Object bus = apiType.getMethod("getEventBus").invoke(api);
            Object channel = busType.getMethod("get", Class.class).invoke(bus, flagType);

            Method userId = Class.forName(API + "GrimIdentity", true, loader).getMethod("getUniqueId");
            Class<?> checkType = Class.forName(API + "AbstractCheck", true, loader);
            Method checkNameMethod = checkType.getMethod("getCheckName");
            Method violationsMethod = checkType.getMethod("getViolations");

            Object handle;
            boolean withHandle;
            try {
                handle = apiType.getMethod("getGrimPlugin", Object.class).invoke(api, plugin);
                withHandle = true;
            } catch (NoSuchMethodException older) {
                // Older GrimAPI without getGrimPlugin(): the deprecated overload takes the plugin itself.
                handle = plugin;
                withHandle = false;
            }
            Class<?> ownerType = withHandle ? grimPluginType : Object.class;
            Method subscribe;
            boolean supportsPriority;
            try {
                subscribe = channelType.getMethod("onFlagSupplier", ownerType, handlerType,
                        int.class, boolean.class);
                supportsPriority = true;
            } catch (NoSuchMethodException older) {
                // Compatibility with early typed-channel builds that only exposed the defaults.
                subscribe = channelType.getMethod("onFlagSupplier", ownerType, handlerType);
                supportsPriority = false;
            }

            Method unregister = null;
            try {
                unregister = busType.getMethod("unregisterAllListeners", withHandle ? grimPluginType : Object.class);
            } catch (NoSuchMethodException ignored) {
                // Grim sweeps listeners of disabled plugins itself; unregistering is only tidiness.
            }

            InvocationHandler dispatcher = this::dispatch;
            Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{handlerType}, dispatcher);

            this.userUniqueId = userId;
            this.checkName = checkNameMethod;
            this.checkViolations = violationsMethod;
            this.eventBus = bus;
            this.grimPluginHandle = handle;
            this.unregisterAll = unregister;
            this.unregisterWithHandle = withHandle;
            if (supportsPriority) {
                // Use Grim's highest supported priority and receive already-cancelled flags.
                // A later listener at the same priority can still change the final cancellation state.
                subscribe.invoke(channel, handle, listener, Integer.MAX_VALUE, true);
            } else {
                subscribe.invoke(channel, handle, listener);
            }
            registered = true;

            String version = "";
            try {
                version = " " + apiType.getMethod("getGrimVersion").invoke(api);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // Cosmetic only.
            }
            plugin.getLogger().info("GrimAC" + version + " detected: a replay clip is saved as a report when Grim flags a player.");
            return true;
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            plugin.getLogger().warning("GrimAC clip trigger could not be enabled yet: "
                    + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("GrimAC clip trigger is unavailable (unsupported GrimAC version?): "
                    + ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
        return false;
    }

    /**
     * Retries the subscription a few times, because GrimAC may not have published its API yet when
     * That'sABan enables.
     */
    void registerWithRetry() {
        if (!policy.settings().enabled() || register()) {
            return;
        }
        if (plugin.getServer().getPluginManager().getPlugin(GRIM_PLUGIN) == null) {
            plugin.getLogger().info("GrimAC is not installed; automatic clips on Grim flags are inactive.");
            return;
        }
        int[] attempts = {0};
        plugin.getServer().getScheduler().runTaskTimer(plugin, task -> {
            if (registered || ++attempts[0] > 5 || !policy.settings().enabled() || register()) {
                task.cancel();
            }
        }, 100L, 100L);
    }

    void shutdown() {
        // Stop accepting new flags before flushing observations, otherwise a concurrent Netty
        // callback could start a new observation after the shutdown snapshot was taken.
        shuttingDown = true;
        // Save what has been observed so far; ReportManager.shutdown() waits for the writes.
        for (UUID id : honeypot.observingPlayers()) {
            try {
                finishObservation(id, plugin.getServer().getPlayer(id), "server stopping");
            } catch (RuntimeException ignored) {
                // Best effort during shutdown.
            }
        }
        registered = false;
        if (eventBus == null || unregisterAll == null || grimPluginHandle == null) {
            return;
        }
        try {
            unregisterAll.invoke(eventBus, grimPluginHandle);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            // Grim may already be shutting down; it also sweeps listeners of disabled plugins.
        }
    }

    /**
     * LOWEST so this runs before the replay buffer of the leaving player is released: a cheater who
     * disconnects during an observation must still get a clip.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        policy.forget(player.getUniqueId());
        if (honeypot.isObserving(player.getUniqueId())) {
            finishObservation(player.getUniqueId(), player, "player left the server");
        }
    }

    /** Runs on Grim's netty threads. Must be cheap and must never throw. */
    private Object dispatch(Object proxy, Method method, Object[] args) {
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> "ThatsABan GrimAC flag listener";
            };
        }
        boolean cancelled = args != null && args.length > 0
                && args[args.length - 1] instanceof Boolean value && value;
        if (shuttingDown) {
            return cancelled;
        }
        if (args != null && args.length == 4 && "onFlag".equals(method.getName()) && !cancelled) {
            try {
                if (handleFlag(args[0], args[1], args[2])) {
                    return true; // honeypot observation: Grim must not act on this flag
                }
            } catch (Throwable error) {
                if (error instanceof VirtualMachineError vme) {
                    throw vme;
                }
                if (error instanceof ThreadDeath threadDeath) {
                    throw threadDeath;
                }
                int n = errors.incrementAndGet();
                if (n == 1 || n % 1000 == 0) {
                    Throwable cause = error instanceof InvocationTargetException && error.getCause() != null
                            ? error.getCause() : error;
                    plugin.getLogger().warning("Could not process a GrimAC flag (" + n + " time(s) so far): "
                            + cause.getClass().getSimpleName() + ": " + cause.getMessage());
                }
            }
        }
        // Outside an observation Grim's own decision about the flag stays untouched. If anything
        // above failed, Grim keeps acting (fail open).
        return cancelled;
    }

    /** @return true if Grim must not act on this flag (honeypot observation) */
    private boolean handleFlag(Object user, Object check, Object verboseSupplier) throws ReflectiveOperationException {
        UUID id = (UUID) userUniqueId.invoke(user);
        String name = (String) checkName.invoke(check);
        // Grim fires the event before it increments the violation level.
        double violations = ((Number) checkViolations.invoke(check)).doubleValue() + 1.0;

        if (honeypot.settings().enabled()) {
            boolean eligible = policy.eligible(name, violations);
            GrimHoneypot.Verdict verdict = honeypot.onFlag(
                    id, name, eligible, () -> reports.canRecord(id), clock.getAsLong());
            if (verdict == GrimHoneypot.Verdict.SUPPRESS) {
                return true;
            }
            if (verdict == GrimHoneypot.Verdict.START) {
                try {
                    String firstVerbose = evaluate(verboseSupplier);
                    plugin.getServer().getScheduler().runTask(plugin,
                            () -> beginObservation(id, name, firstVerbose));
                } catch (Throwable failure) {
                    honeypot.abort(id);
                    throw propagate(failure); // fail open; never leave an observation without an end task
                }
                return true;
            }
            return false;
        }

        long now = System.currentTimeMillis();
        long triggerToken = policy.reserveTrigger(id, name, violations, now);
        if (triggerToken == 0L) {
            return false;
        }
        try {
            String detail = evaluate(verboseSupplier);
            plugin.getServer().getScheduler().runTask(plugin,
                    () -> startClip(id, name, violations, detail, triggerToken));
        } catch (Throwable failure) {
            policy.refund(id, triggerToken);
            throw propagate(failure); // fail open and return the reserved rate-limit slot
        }
        return false;
    }

    private static RuntimeException propagate(Throwable failure) {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        return new IllegalStateException(failure);
    }

    /** Evaluated only for the rare flag that passes the filters; the supplier may be costly. */
    private static String evaluate(Object verboseSupplier) {
        if (verboseSupplier instanceof Supplier<?> supplier) {
            Object text = supplier.get();
            return text == null ? "" : text.toString();
        }
        return "";
    }

    /** Main thread: the first flag was suppressed; now announce and schedule the end of the observation. */
    private void beginObservation(UUID id, String check, String verbose) {
        Player target = plugin.getServer().getPlayer(id);
        if (target == null || !target.isOnline() || !honeypot.isObserving(id)) {
            honeypot.abort(id);
            return;
        }
        honeypot.noteFirst(id, verbose);
        long remainingMillis = honeypot.remainingObserveMillis(id, clock.getAsLong());
        if (remainingMillis <= 0L) {
            finishObservation(id, target, null);
            return;
        }
        long seconds = (remainingMillis + 999L) / 1000L;
        if (plugin.getConfig().getBoolean("grim.notify-staff", true)) {
            try {
                reports.notifyStaffText(target.getName() + " was flagged by GrimAC (" + GrimFlagPolicy.clean(check)
                        + "). Grim will not intervene for " + seconds + " s while the replay clip records the behavior.");
            } catch (Throwable notificationFailure) {
                if (notificationFailure instanceof VirtualMachineError vme) throw vme;
                if (notificationFailure instanceof ThreadDeath threadDeath) throw threadDeath;
                plugin.getLogger().warning("Could not notify staff about a GrimAC honeypot observation: "
                        + notificationFailure.getClass().getSimpleName());
            }
        }
        long remainingTicks = Math.max(1L, (remainingMillis + 49L) / 50L);
        try {
            plugin.getServer().getScheduler().runTaskLater(plugin,
                    () -> finishObservation(id, null, null), remainingTicks);
        } catch (Throwable schedulingFailure) {
            if (schedulingFailure instanceof VirtualMachineError vme) throw vme;
            if (schedulingFailure instanceof ThreadDeath threadDeath) throw threadDeath;
            plugin.getLogger().warning("Could not schedule the end of a GrimAC honeypot observation: "
                    + schedulingFailure.getClass().getSimpleName());
            finishObservation(id, target, "observation timer could not be scheduled");
        }
    }

    /**
     * Main thread. Ends an observation, saves the clip and lets Grim enforce again.
     *
     * @param online the player if already known (quit event), otherwise looked up
     */
    private void finishObservation(UUID id, Player online, String earlyReason) {
        GrimHoneypot.Summary summary = honeypot.finish(id, clock.getAsLong(), earlyReason);
        if (summary == null) {
            return; // already finished by a quit or shutdown
        }
        honeypot.purgeExpired(clock.getAsLong());
        Player target = online != null ? online : plugin.getServer().getPlayer(id);
        if (target == null) {
            plugin.getLogger().warning("A GrimAC honeypot observation ended after the player had left; no clip was saved.");
            return;
        }
        int maxLength = Math.max(1, Math.min(1000, plugin.getConfig().getInt("reports.max-reason-length", 200)));
        try {
            if (!reports.submitAutomatic(target, GrimHoneypot.describe(summary, maxLength))) {
                plugin.getLogger().warning("The honeypot observation of " + target.getName()
                        + " ended, but the replay clip could not be started.");
            }
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError vme) throw vme;
            if (failure instanceof ThreadDeath threadDeath) throw threadDeath;
            plugin.getLogger().warning("The honeypot observation of " + target.getName()
                    + " ended, but report creation failed: " + failure.getClass().getSimpleName());
        }
    }

    /** Main thread. */
    private void startClip(UUID id, String check, double violations, String verbose, long triggerToken) {
        Player target = plugin.getServer().getPlayer(id);
        if (target == null || !target.isOnline()) {
            policy.refund(id, triggerToken);
            return;
        }
        int maxLength = Math.max(1, Math.min(1000, plugin.getConfig().getInt("reports.max-reason-length", 200)));
        String reason = GrimFlagPolicy.buildReason(check, violations, verbose, maxLength);
        try {
            if (reports.submitAutomatic(target, reason)) {
                policy.commit(triggerToken);
            } else {
                policy.refund(id, triggerToken);
            }
        } catch (Throwable failure) {
            policy.refund(id, triggerToken);
            if (failure instanceof VirtualMachineError vme) throw vme;
            if (failure instanceof ThreadDeath threadDeath) throw threadDeath;
            plugin.getLogger().warning("Automatic GrimAC report for " + target.getName()
                    + " could not be created: " + failure.getClass().getSimpleName());
        }
    }
}
