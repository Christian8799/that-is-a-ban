package io.github.christian8799.thatsaban;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

/**
 * Per-player honeypot cycle for GrimAC flags. It has no Bukkit dependency and is called from
 * Grim's netty threads, so every transition happens atomically per player.
 *
 * <pre>
 *   armed --first eligible flag--> OBSERVING --observe time over / player leaves--> ENFORCED --rearm time over--> armed
 * </pre>
 *
 * While OBSERVING, every flag of the player is suppressed (the caller cancels Grim's flag), so Grim's
 * normal handling of those flags, including flag-triggered setbacks and punishments, is suppressed.
 * Independent corrections that do not originate from a flag may still occur. While ENFORCED, Grim
 * acts normally and the honeypot ignores the player until the re-arm time has passed.
 *
 * <p>All times are monotonic milliseconds supplied by the caller. State lives in memory only: a
 * restart arms the honeypot again for everyone.
 */
final class GrimHoneypot {
    private static final long HOUR_MILLIS = 3_600_000L;
    private static final int MAX_DISTINCT_CHECKS = 64;

    /**
     * @param observeMillis    how long Grim stays out of the way after the first flag
     * @param rearmMillis      how long Grim enforces normally before the honeypot arms again
     * @param maxStartsPerHour server-wide cap for new observations per hour; 0 = unlimited
     */
    record Settings(boolean enabled, long observeMillis, long rearmMillis, int maxStartsPerHour) {
        static Settings disabled() {
            return new Settings(false, 60_000L, 3 * HOUR_MILLIS, 60);
        }
    }

    enum Verdict {
        /** The honeypot is not involved: Grim acts normally. */
        IGNORE,
        /** First flag: start observing and suppress Grim for this flag. */
        START,
        /** Inside an observation: suppress Grim for this flag. */
        SUPPRESS
    }

    /** @param checks flag counts per check name, highest first */
    record Summary(long observedMillis, long totalFlags, List<Map.Entry<String, Long>> checks,
                   String firstCheck, String firstVerbose, String endedEarlyReason) {}

    private enum Phase { OBSERVING, ENFORCED }

    private static final class Entry {
        volatile Phase phase = Phase.OBSERVING;
        final long startedAt;
        final long observeUntil;
        final boolean hourlySlotCounted;
        final long hourlyWindowStart;
        volatile long rearmAt;
        final ConcurrentHashMap<String, LongAdder> checks = new ConcurrentHashMap<>();
        final LongAdder total = new LongAdder();
        volatile String firstCheck = "";
        volatile String firstVerbose = "";

        Entry(long startedAt, long observeUntil, boolean hourlySlotCounted, long hourlyWindowStart) {
            this.startedAt = startedAt;
            this.observeUntil = observeUntil;
            this.hourlySlotCounted = hourlySlotCounted;
            this.hourlyWindowStart = hourlyWindowStart;
        }

        void record(String check) {
            total.increment();
            String name = check == null || check.isBlank() ? "unknown" : check;
            LongAdder adder = checks.get(name);
            if (adder == null) {
                // Reserve one map entry for the overflow bucket so the configured bound is strict.
                if (checks.size() >= MAX_DISTINCT_CHECKS - 1) {
                    name = "other";
                }
                adder = checks.computeIfAbsent(name, k -> new LongAdder());
            }
            adder.increment();
        }
    }

    private volatile Settings settings = Settings.disabled();
    private final ConcurrentHashMap<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final Object windowLock = new Object();
    private boolean windowOpen;
    private long windowStart;
    private int windowCount;

    void update(Settings next) {
        this.settings = next;
    }

    Settings settings() {
        return settings;
    }

    /**
     * Decides what happens to one Grim flag.
     *
     * @param eligibleToStart whether this flag may start a new observation (the caller checks the
     *                        violation level, ignored checks and that a clip can be recorded)
     */
    Verdict onFlag(UUID player, String check, boolean eligibleToStart, long now) {
        return onFlag(player, check, eligibleToStart, () -> true, now);
    }

    /**
     * The availability check is deferred until the player is armed and an eligible flag arrives.
     * This avoids taking the replay-buffer lock for every flag during observation and re-arm.
     */
    Verdict onFlag(UUID player, String check, boolean eligibleToStart,
                   BooleanSupplier clipAvailable, long now) {
        Settings current = settings;
        if (!current.enabled() || player == null) {
            return Verdict.IGNORE;
        }
        Verdict[] result = {Verdict.IGNORE};
        entries.compute(player, (id, entry) -> {
            if (entry != null && entry.phase == Phase.OBSERVING) {
                if (now < entry.observeUntil) {
                    entry.record(check);
                    result[0] = Verdict.SUPPRESS;
                }
                // Time is up but finish() has not run yet: Grim already acts again.
                return entry;
            }
            if (entry != null && now < entry.rearmAt) {
                return entry; // ENFORCED
            }
            // Armed (never flagged, or the re-arm time has passed).
            if (eligibleToStart && clipAvailable.getAsBoolean()) {
                StartSlot slot = takeStart(current.maxStartsPerHour(), now);
                if (slot.allowed()) {
                    Entry started = new Entry(now, now + current.observeMillis(),
                            slot.counted(), slot.windowStart());
                    started.firstCheck = check == null ? "" : check;
                    started.record(check);
                    result[0] = Verdict.START;
                    return started;
                }
            }
            return null;
        });
        return result[0];
    }

    /** Stores the verbose text of the flag that started the observation (for the report). */
    void noteFirst(UUID player, String verbose) {
        Entry entry = entries.get(player);
        if (entry != null && entry.phase == Phase.OBSERVING && verbose != null) {
            entry.firstVerbose = verbose;
        }
    }

    /**
     * Ends the observation and switches the player to ENFORCED.
     *
     * @param endedEarlyReason null if the observation ran its full time
     * @return what was observed, or null if the player was not being observed (already finished)
     */
    Summary finish(UUID player, long now, String endedEarlyReason) {
        Summary[] result = {null};
        entries.computeIfPresent(player, (id, entry) -> {
            if (entry.phase != Phase.OBSERVING) {
                return entry;
            }
            long end = Math.min(now, entry.observeUntil);
            List<Map.Entry<String, Long>> counts = new ArrayList<>();
            entry.checks.forEach((name, count) -> counts.add(Map.entry(name, count.sum())));
            counts.sort(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                    .thenComparing(Map.Entry.comparingByKey()));
            result[0] = new Summary(Math.max(0L, end - entry.startedAt), entry.total.sum(),
                    List.copyOf(counts), entry.firstCheck, entry.firstVerbose, endedEarlyReason);
            entry.checks.clear(); // the summary has its own copy
            entry.phase = Phase.ENFORCED;
            entry.rearmAt = now + settings.rearmMillis();
            return entry;
        });
        return result[0];
    }

    /** Drops an observation that could not be started, and returns its hourly slot. */
    void abort(UUID player) {
        Entry[] removed = {null};
        entries.computeIfPresent(player, (id, entry) -> {
            if (entry.phase == Phase.OBSERVING) {
                removed[0] = entry;
                return null;
            }
            return entry;
        });
        Entry entry = removed[0];
        if (entry != null && entry.hourlySlotCounted) {
            synchronized (windowLock) {
                if (windowStart == entry.hourlyWindowStart && windowCount > 0) {
                    windowCount--;
                }
            }
        }
    }

    boolean isObserving(UUID player) {
        Entry entry = entries.get(player);
        return entry != null && entry.phase == Phase.OBSERVING;
    }

    /** Remaining observation time, based on the original flag timestamp rather than task start. */
    long remainingObserveMillis(UUID player, long now) {
        Entry entry = entries.get(player);
        if (entry == null || entry.phase != Phase.OBSERVING) {
            return 0L;
        }
        return Math.max(0L, entry.observeUntil - now);
    }

    List<UUID> observingPlayers() {
        List<UUID> ids = new ArrayList<>();
        entries.forEach((id, entry) -> {
            if (entry.phase == Phase.OBSERVING) {
                ids.add(id);
            }
        });
        return ids;
    }

    /** Removes players whose re-arm time has passed; call from time to time to bound memory. */
    void purgeExpired(long now) {
        entries.entrySet().removeIf(e -> e.getValue().phase == Phase.ENFORCED && now >= e.getValue().rearmAt);
    }

    private record StartSlot(boolean allowed, boolean counted, long windowStart) {}

    private StartSlot takeStart(int maxPerHour, long now) {
        if (maxPerHour <= 0) {
            return new StartSlot(true, false, 0L);
        }
        synchronized (windowLock) {
            if (!windowOpen || now - windowStart >= HOUR_MILLIS || now < windowStart) {
                windowOpen = true;
                windowStart = now;
                windowCount = 0;
            }
            if (windowCount >= maxPerHour) {
                return new StartSlot(false, false, 0L);
            }
            windowCount++;
            return new StartSlot(true, true, windowStart);
        }
    }

    /** One-line report reason: duration, flag counts per check, and why it ended early, if it did. */
    static String describe(Summary summary, int maxLength) {
        StringBuilder text = new StringBuilder("GrimAC honeypot, ")
                .append(Math.round(summary.observedMillis() / 1000.0)).append(" s observed, ")
                .append(summary.totalFlags()).append(summary.totalFlags() == 1 ? " flag" : " flags");
        List<Map.Entry<String, Long>> checks = summary.checks();
        if (!checks.isEmpty()) {
            text.append(": ");
            int shown = Math.min(5, checks.size());
            for (int i = 0; i < shown; i++) {
                if (i > 0) {
                    text.append(", ");
                }
                text.append(GrimFlagPolicy.clean(checks.get(i).getKey())).append(" x").append(checks.get(i).getValue());
            }
            if (checks.size() > shown) {
                text.append(" (+").append(checks.size() - shown).append(" more)");
            }
        }
        if (summary.endedEarlyReason() != null) {
            text.append(" - ").append(GrimFlagPolicy.clean(summary.endedEarlyReason()));
        }
        String detail = summary.firstVerbose() == null ? "" : GrimFlagPolicy.clean(summary.firstVerbose());
        if (!detail.isEmpty()) {
            text.append(" - first flag: ").append(detail);
        }
        int limit = Math.max(1, maxLength);
        if (text.length() > limit) {
            return limit == 1 ? text.substring(0, 1) : text.substring(0, limit - 1) + "…";
        }
        return text.toString();
    }
}
