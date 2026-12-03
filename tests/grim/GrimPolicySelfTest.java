package io.github.christian8799.thatsaban;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Framework-free checks for {@link GrimFlagPolicy}; run by CI with plain javac, see
 * .github/workflows/build.yml. The class has no Bukkit dependency.
 */
public final class GrimPolicySelfTest {
    private static int failures;

    private static void check(boolean ok, String name) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    private static GrimFlagPolicy policy(boolean enabled, double minVl, long cooldownMs, int maxPerHour, String... ignored) {
        GrimFlagPolicy policy = new GrimFlagPolicy();
        policy.update(new GrimFlagPolicy.Settings(enabled, minVl, cooldownMs, maxPerHour,
                GrimFlagPolicy.normalizeCheckNames(List.of(ignored))));
        return policy;
    }

    public static void main(String[] args) throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        long t = 1_000_000L;

        GrimFlagPolicy p = policy(true, 1.0, 60_000L, 0);
        check(p.shouldTrigger(a, "Reach", 1.0, t), "first flag triggers");
        check(!p.shouldTrigger(a, "Reach", 2.0, t + 59_999L), "second flag inside the cooldown is suppressed");
        check(p.shouldTrigger(a, "Reach", 3.0, t + 60_000L), "flag after the cooldown triggers again");
        check(p.shouldTrigger(b, "Reach", 1.0, t), "cooldown is per player");

        p = policy(false, 1.0, 60_000L, 0);
        check(!p.shouldTrigger(a, "Reach", 9.0, t), "disabled policy never triggers");

        p = policy(true, 3.0, 0L, 0, "Timer", " BadPackets ");
        check(!p.shouldTrigger(a, "Reach", 2.0, t), "below the minimum violation level");
        check(p.shouldTrigger(a, "Reach", 3.0, t), "at the minimum violation level");
        check(!p.shouldTrigger(a, "timer", 50.0, t), "ignored check, case-insensitive");
        check(!p.shouldTrigger(a, "BADPACKETS", 50.0, t), "ignored check, whitespace in config is trimmed");

        p = policy(true, 1.0, 60_000L, 0);
        long triggerToken = p.reserveTrigger(a, "Reach", 1.0, t);
        check(triggerToken != 0L, "triggers");
        p.refund(a, triggerToken);
        check(p.shouldTrigger(a, "Reach", 1.0, t + 1L), "refund gives the cooldown back");
        p.forget(a);
        check(p.shouldTrigger(a, "Reach", 1.0, t + 2L), "forgotten player starts fresh");

        // hourly cap with a fresh policy
        p = policy(true, 1.0, 0L, 3);
        int granted = 0;
        for (int i = 0; i < 10; i++) {
            if (p.shouldTrigger(UUID.randomUUID(), "Reach", 1.0, t)) granted++;
        }
        check(granted == 3, "hourly cap grants exactly 3 (got " + granted + ")");
        check(p.shouldTrigger(UUID.randomUUID(), "Reach", 1.0, t + 3_600_000L), "a new hour opens a new window");
        UUID refunded = UUID.randomUUID();
        p = policy(true, 1.0, 0L, 1);
        long refundedToken = p.reserveTrigger(refunded, "Reach", 1.0, t);
        check(refundedToken != 0L && !p.shouldTrigger(UUID.randomUUID(), "Reach", 1.0, t), "cap of 1 is exhausted");
        p.refund(refunded, refundedToken);
        check(p.shouldTrigger(UUID.randomUUID(), "Reach", 1.0, t), "refund also returns the hourly slot");

        // A quit may clear the per-player cooldown before the queued main-thread task can refund.
        p = policy(true, 1.0, 0L, 1);
        UUID disconnected = UUID.randomUUID();
        long disconnectedToken = p.reserveTrigger(disconnected, "Reach", 1.0, t);
        p.forget(disconnected);
        p.refund(disconnected, disconnectedToken);
        check(p.shouldTrigger(UUID.randomUUID(), "Reach", 1.0, t),
                "a failed clip still returns its hourly slot after the player disconnects");

        // Same-millisecond triggers with zero cooldown still have distinct rollback tokens.
        p = policy(true, 1.0, 0L, 0);
        long firstToken = p.reserveTrigger(a, "Reach", 1.0, t);
        long secondToken = p.reserveTrigger(a, "Reach", 1.0, t);
        p.refund(a, firstToken);
        check(firstToken != 0L && secondToken != 0L && firstToken != secondToken
                && p.reserveTrigger(a, "Reach", 1.0, t) != 0L,
                "refunding an earlier same-millisecond clip cannot erase a later reservation");

        // Refunding a delayed clip from the previous hour must not reduce the new hour's quota.
        p = policy(true, 1.0, 0L, 1);
        UUID previousHour = UUID.randomUUID();
        long previousHourToken = p.reserveTrigger(previousHour, "Reach", 1.0, t);
        check(previousHourToken != 0L, "previous hour slot is consumed");
        check(p.shouldTrigger(UUID.randomUUID(), "Reach", 1.0, t + 3_600_000L), "new hour slot is consumed");
        p.refund(previousHour, previousHourToken);
        check(!p.shouldTrigger(UUID.randomUUID(), "Reach", 1.0, t + 3_600_001L),
                "refund from previous hour cannot free a current-hour slot");

        // many threads, one player: exactly one trigger
        GrimFlagPolicy shared = policy(true, 1.0, 60_000L, 0);
        UUID hot = UUID.randomUUID();
        AtomicInteger hits = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            futures.add(pool.submit(() -> {
                for (int k = 0; k < 50_000; k++) {
                    if (shared.shouldTrigger(hot, "Reach", 1.0, t)) hits.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : futures) f.get();
        pool.shutdown();
        check(hits.get() == 1, "400,000 concurrent flags of one player trigger once (got " + hits.get() + ")");

        // reason text
        check(GrimFlagPolicy.buildReason("Reach", 3.0, "dist=3.4", 200).equals("GrimAC: Reach (VL 3) - dist=3.4"), "reason: integer VL");
        check(GrimFlagPolicy.buildReason("Reach", 2.5, "", 200).equals("GrimAC: Reach (VL 2.5)"), "reason: fractional VL, no verbose");
        check(GrimFlagPolicy.buildReason("Re\nach§c", 1.0, "a\u0000b\n\tc  d", 200).equals("GrimAC: Re ach c (VL 1) - a b c d"),
                "reason: control characters and section signs are removed");
        String longText = GrimFlagPolicy.buildReason("Reach", 1.0, "x".repeat(500), 50);
        check(longText.length() == 50 && longText.endsWith("…"), "reason is truncated to the limit");
        check(GrimFlagPolicy.buildReason(null, 1.0, null, 200).equals("GrimAC: unknown check (VL 1)"), "reason: missing check name");

        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
