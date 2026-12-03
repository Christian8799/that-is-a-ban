package io.github.christian8799.thatsaban;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decides which GrimAC flags may start an automatic replay clip. It has no Bukkit dependency and
 * is called concurrently from Grim's netty threads, so it must stay cheap and thread-safe.
 *
 * <p>Grim can flag a player many times per second. Without limits every flag would create a
 * report and a multi-megabyte replay file, which is why a per-player cooldown and a server-wide
 * hourly cap apply.
 */
final class GrimFlagPolicy {
    private static final long HOUR_MILLIS = 3_600_000L;

    /**
     * @param minViolations  violation level (after the flag) a check must reach
     * @param cooldownMillis minimum time between two clips of the same player
     * @param maxPerHour     server-wide cap per hour; 0 = unlimited
     * @param ignoredChecks  lower-case check names that never trigger a clip
     */
    record Settings(boolean enabled, double minViolations, long cooldownMillis,
                    int maxPerHour, Set<String> ignoredChecks) {
        static Settings disabled() {
            return new Settings(false, 1.0, 60_000L, 60, Set.of());
        }
    }

    private volatile Settings settings = Settings.disabled();
    private record Trigger(long triggeredAt, long token, boolean hourlySlotCounted, long hourlyWindowStart) {}

    private final ConcurrentHashMap<UUID, Trigger> lastTrigger = new ConcurrentHashMap<>();
    /** Reservations remain refundable even if a player quits before the main-thread task runs. */
    private final ConcurrentHashMap<Long, Trigger> pending = new ConcurrentHashMap<>();
    private final AtomicLong triggerSequence = new AtomicLong();
    private final Object windowLock = new Object();
    private long windowStartMillis;
    private int windowCount;

    void update(Settings next) {
        this.settings = next;
    }

    Settings settings() {
        return settings;
    }

    static Set<String> normalizeCheckNames(Iterable<String> names) {
        Set<String> result = new HashSet<>();
        for (String name : names) {
            if (name != null && !name.isBlank()) {
                result.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }
        return Set.copyOf(result);
    }

    /**
     * @param violationsAfterFlag the check's violation level including the flag being reported
     * @return a unique reservation token, or {@code 0} if this flag may not start a clip. Pass the
     *         token to {@link #refund(UUID, long)} if no clip could be started.
     */
    long reserveTrigger(UUID player, String checkName, double violationsAfterFlag, long nowMillis) {
        Settings current = settings;
        if (player == null || !eligible(current, checkName, violationsAfterFlag)) {
            return 0L;
        }
        long[] token = {0L};
        lastTrigger.compute(player, (id, last) -> {
            if (last != null && nowMillis - last.triggeredAt() < current.cooldownMillis()) {
                return last;
            }
            StartSlot slot = takeGlobalSlot(current.maxPerHour(), nowMillis);
            if (!slot.allowed()) {
                return last;
            }
            long nextToken = triggerSequence.incrementAndGet();
            if (nextToken == 0L) {
                nextToken = triggerSequence.incrementAndGet();
            }
            token[0] = nextToken;
            Trigger trigger = new Trigger(nowMillis, nextToken, slot.counted(), slot.windowStart());
            pending.put(nextToken, trigger);
            return trigger;
        });
        return token[0];
    }

    /** Convenience predicate for policy-only callers; a successful reservation is committed. */
    boolean shouldTrigger(UUID player, String checkName, double violationsAfterFlag, long nowMillis) {
        long token = reserveTrigger(player, checkName, violationsAfterFlag, nowMillis);
        if (token == 0L) {
            return false;
        }
        commit(token);
        return true;
    }

    /** Marks a reservation as accepted; its cooldown and hourly slot remain consumed. */
    void commit(long token) {
        pending.remove(token);
    }

    /** Stateless filter: enabled, not an ignored check, and the violation level is high enough. */
    boolean eligible(String checkName, double violationsAfterFlag) {
        return eligible(settings, checkName, violationsAfterFlag);
    }

    private static boolean eligible(Settings current, String checkName, double violationsAfterFlag) {
        if (!current.enabled()) {
            return false;
        }
        if (checkName != null && current.ignoredChecks().contains(checkName.toLowerCase(Locale.ROOT))) {
            return false;
        }
        return violationsAfterFlag >= current.minViolations();
    }

    /** Gives back the cooldown and hourly slot of a trigger whose clip could not be started. */
    void refund(UUID player, long token) {
        Trigger trigger = pending.remove(token);
        if (trigger == null) {
            return;
        }
        lastTrigger.computeIfPresent(player, (id, current) ->
                current.token() == token ? null : current);
        if (trigger.hourlySlotCounted()) {
            synchronized (windowLock) {
                if (windowStartMillis == trigger.hourlyWindowStart() && windowCount > 0) {
                    windowCount--;
                }
            }
        }
    }

    /** Forget a player who left, so the map cannot grow without bound. */
    void forget(UUID player) {
        lastTrigger.remove(player);
    }

    private record StartSlot(boolean allowed, boolean counted, long windowStart) {}

    private StartSlot takeGlobalSlot(int maxPerHour, long nowMillis) {
        if (maxPerHour <= 0) {
            return new StartSlot(true, false, 0L);
        }
        synchronized (windowLock) {
            if (nowMillis - windowStartMillis >= HOUR_MILLIS || nowMillis < windowStartMillis) {
                windowStartMillis = nowMillis;
                windowCount = 0;
            }
            if (windowCount >= maxPerHour) {
                return new StartSlot(false, false, 0L);
            }
            windowCount++;
            return new StartSlot(true, true, windowStartMillis);
        }
    }

    /** One-line report reason: the check, its violation level and the sanitized verbose text. */
    static String buildReason(String checkName, double violations, String verbose, int maxLength) {
        String check = checkName == null || checkName.isBlank() ? "unknown check" : clean(checkName);
        String vl = violations == Math.rint(violations)
                ? Long.toString((long) violations)
                : String.format(Locale.ROOT, "%.1f", violations);
        StringBuilder text = new StringBuilder("GrimAC: ").append(check).append(" (VL ").append(vl).append(')');
        String detail = verbose == null ? "" : clean(verbose);
        if (!detail.isEmpty()) {
            text.append(" - ").append(detail);
        }
        int limit = Math.max(1, maxLength);
        if (text.length() > limit) {
            return limit == 1 ? text.substring(0, 1) : text.substring(0, limit - 1) + "…";
        }
        return text.toString();
    }

    /** Strips control characters and section signs and collapses whitespace. */
    static String clean(String value) {
        return value.replaceAll("[\\p{Cntrl}§]", " ").replaceAll("\\s+", " ").trim();
    }
}
