package io.github.christian8799.thatsaban;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Framework-free checks for {@link GrimHoneypot}; run by CI with plain javac, see
 * .github/workflows/build.yml. The class has no Bukkit dependency.
 */
public final class GrimHoneypotSelfTest {
    private static int failures;
    private static final long SEC = 1000L;
    private static final long HOUR = 3_600_000L;

    private static void check(boolean ok, String name) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    private static GrimHoneypot honeypot(boolean enabled, long observe, long rearm, int maxStarts) {
        GrimHoneypot pot = new GrimHoneypot();
        pot.update(new GrimHoneypot.Settings(enabled, observe, rearm, maxStarts));
        return pot;
    }

    public static void main(String[] args) throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        long t = -5_000_000L; // monotonic clocks may have any origin, including negative values

        // ---- the full cycle for one player
        GrimHoneypot pot = honeypot(true, 60 * SEC, 3 * HOUR, 0);
        check(pot.onFlag(a, "Reach", true, t) == GrimHoneypot.Verdict.START, "first eligible flag starts the observation");
        check(pot.isObserving(a), "player is being observed");
        AtomicInteger readinessChecks = new AtomicInteger();
        check(pot.onFlag(a, "Reach", true, () -> {
            readinessChecks.incrementAndGet();
            return true;
        }, t + 10 * SEC) == GrimHoneypot.Verdict.SUPPRESS,
                "flags inside the observation are suppressed");
        check(readinessChecks.get() == 0, "replay readiness is not checked during an active observation");
        check(pot.onFlag(a, "Fly", false, t + 59_999L) == GrimHoneypot.Verdict.SUPPRESS, "suppressed even for a different, otherwise ineligible check");
        check(pot.onFlag(a, "Reach", true, t + 60 * SEC) == GrimHoneypot.Verdict.IGNORE, "after the observation time Grim acts again, even before finish() ran");
        check(pot.isObserving(a), "...and the observation is still open until finish() is called");

        pot.noteFirst(a, "dist=3.4");
        GrimHoneypot.Summary summary = pot.finish(a, t + 61 * SEC, null);
        check(summary != null && summary.observedMillis() == 60 * SEC, "finish reports the observed time capped at the observation length");
        check(summary != null && summary.totalFlags() == 3 && summary.checks().get(0).getKey().equals("Reach")
                && summary.checks().get(0).getValue() == 2L, "summary counts the suppressed flags per check");
        check(summary != null && "dist=3.4".equals(summary.firstVerbose()) && "Reach".equals(summary.firstCheck()), "summary keeps the first flag");
        check(pot.finish(a, t + 62 * SEC, null) == null, "a second finish() does nothing");
        check(!pot.isObserving(a), "player is no longer observed");

        check(pot.onFlag(a, "Reach", true, t + 2 * HOUR) == GrimHoneypot.Verdict.IGNORE, "inside the re-arm time Grim enforces normally");
        check(pot.onFlag(a, "Reach", true, t + 61 * SEC + 3 * HOUR - 1) == GrimHoneypot.Verdict.IGNORE, "still enforced one millisecond before the re-arm time");
        check(pot.onFlag(a, "Reach", true, t + 61 * SEC + 3 * HOUR) == GrimHoneypot.Verdict.START, "after the re-arm time the honeypot is armed again");

        // ---- who may start
        pot = honeypot(true, 60 * SEC, 3 * HOUR, 0);
        check(pot.onFlag(a, "Reach", false, t) == GrimHoneypot.Verdict.IGNORE && !pot.isObserving(a), "an ineligible flag (low VL, ignored check, no clip possible) does not start anything");
        AtomicInteger readinessChecksOnStart = new AtomicInteger();
        check(pot.onFlag(a, "Reach", true, () -> {
            readinessChecksOnStart.incrementAndGet();
            return false;
        }, t + 1) == GrimHoneypot.Verdict.IGNORE,
                "a flag without a ready clip does not start an observation");
        check(readinessChecksOnStart.get() == 1, "readiness is checked only when an armed player could start");
        check(pot.onFlag(a, "Reach", true, t + 2) == GrimHoneypot.Verdict.START, "...and does not burn the player's armed state");
        check(pot.onFlag(b, "Timer", true, t) == GrimHoneypot.Verdict.START, "players are independent");

        // ---- disabled
        pot = honeypot(false, 60 * SEC, 3 * HOUR, 0);
        check(pot.onFlag(a, "Reach", true, t) == GrimHoneypot.Verdict.IGNORE, "disabled honeypot never intervenes");
        pot = honeypot(true, 60 * SEC, 3 * HOUR, 0);
        pot.onFlag(a, "Reach", true, t);
        pot.update(new GrimHoneypot.Settings(false, 60 * SEC, 3 * HOUR, 0));
        check(pot.onFlag(a, "Reach", true, t + SEC) == GrimHoneypot.Verdict.IGNORE, "switching it off mid-observation hands control back to Grim at once");

        // ---- early end (player leaves)
        pot = honeypot(true, 60 * SEC, 3 * HOUR, 0);
        pot.onFlag(a, "Reach", true, t);
        pot.onFlag(a, "Reach", true, t + 5 * SEC);
        summary = pot.finish(a, t + 23 * SEC, "player left the server");
        check(summary != null && summary.observedMillis() == 23 * SEC && "player left the server".equals(summary.endedEarlyReason()), "early finish reports the real observed time");
        check(pot.onFlag(a, "Reach", true, t + 24 * SEC) == GrimHoneypot.Verdict.IGNORE, "a player who left and rejoins stays enforced for the re-arm time");

        // ---- abort (could not be scheduled)
        pot = honeypot(true, 60 * SEC, 3 * HOUR, 1);
        check(pot.onFlag(a, "Reach", true, t) == GrimHoneypot.Verdict.START, "cap of 1: first start");
        check(pot.onFlag(b, "Reach", true, t) == GrimHoneypot.Verdict.IGNORE, "cap of 1: second player is not observed");
        pot.abort(a);
        check(!pot.isObserving(a) && pot.onFlag(b, "Reach", true, t + 1) == GrimHoneypot.Verdict.START, "abort frees the hourly slot and the player");
        check(pot.onFlag(UUID.randomUUID(), "Reach", true, t + HOUR + 1) == GrimHoneypot.Verdict.START, "a new hour opens a new window");

        // An abort from the previous hour must not decrement the current hour's quota.
        pot = honeypot(true, 60 * SEC, 3 * HOUR, 1);
        check(pot.onFlag(a, "Reach", true, t) == GrimHoneypot.Verdict.START, "old-hour observation starts");
        check(pot.onFlag(b, "Reach", true, t + HOUR) == GrimHoneypot.Verdict.START, "new-hour observation starts");
        pot.abort(a);
        check(pot.onFlag(UUID.randomUUID(), "Reach", true, t + HOUR + 1) == GrimHoneypot.Verdict.IGNORE,
                "aborting an old observation cannot free the new hour's slot");

        pot = honeypot(true, 60 * SEC, 3 * HOUR, 0);
        pot.onFlag(a, "Reach", true, t);
        check(pot.remainingObserveMillis(a, t + 10 * SEC) == 50 * SEC,
                "remaining observation time is measured from the first flag");
        check(pot.remainingObserveMillis(a, t + 60 * SEC) == 0L,
                "remaining observation time is zero at the original deadline");

        // ---- purge keeps observed players and drops expired ones
        pot = honeypot(true, 60 * SEC, HOUR, 0);
        pot.onFlag(a, "Reach", true, t);
        pot.onFlag(b, "Reach", true, t);
        pot.finish(b, t + 60 * SEC, null);
        pot.purgeExpired(t + 60 * SEC + HOUR);
        check(pot.isObserving(a) && pot.observingPlayers().equals(List.of(a)), "purge never removes an open observation");
        check(pot.onFlag(b, "Reach", true, t + 60 * SEC + HOUR) == GrimHoneypot.Verdict.START, "an expired player was purged and is armed");

        // ---- many threads, one player: exactly one START, everything else suppressed
        GrimHoneypot shared = honeypot(true, 60 * SEC, 3 * HOUR, 0);
        UUID hot = UUID.randomUUID();
        AtomicInteger starts = new AtomicInteger();
        AtomicInteger suppressed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            futures.add(pool.submit(() -> {
                for (int k = 0; k < 50_000; k++) {
                    GrimHoneypot.Verdict v = shared.onFlag(hot, "Reach", true, t);
                    if (v == GrimHoneypot.Verdict.START) starts.incrementAndGet();
                    else if (v == GrimHoneypot.Verdict.SUPPRESS) suppressed.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : futures) f.get();
        pool.shutdown();
        GrimHoneypot.Summary hotSummary = shared.finish(hot, t + SEC, null);
        check(starts.get() == 1 && suppressed.get() == 399_999 && hotSummary != null && hotSummary.totalFlags() == 400_000L,
                "400,000 concurrent flags: 1 start, 399,999 suppressed, all counted (" + starts.get() + "/" + suppressed.get() + ")");

        // ---- report reason
        GrimHoneypot.Summary s = new GrimHoneypot.Summary(60 * SEC, 134,
                List.of(java.util.Map.entry("Reach", 80L), java.util.Map.entry("Fly", 54L)), "Reach", "dist=3.4", null);
        check(GrimHoneypot.describe(s, 300).equals("GrimAC honeypot, 60 s observed, 134 flags: Reach x80, Fly x54 - first flag: dist=3.4"), "reason text");
        s = new GrimHoneypot.Summary(23 * SEC, 1, List.of(java.util.Map.entry("Reach", 1L)), "Reach", "", "player left the server");
        check(GrimHoneypot.describe(s, 300).equals("GrimAC honeypot, 23 s observed, 1 flag: Reach x1 - player left the server"), "reason text for an early end");
        List<java.util.Map.Entry<String, Long>> many = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) many.add(java.util.Map.entry("C" + i, (long) (10 - i)));
        s = new GrimHoneypot.Summary(60 * SEC, 52, many, "C0", "", null);
        check(GrimHoneypot.describe(s, 300).contains("C0 x10, C1 x9, C2 x8, C3 x7, C4 x6 (+3 more)"), "reason lists the five busiest checks");
        check(GrimHoneypot.describe(s, 40).length() == 40 && GrimHoneypot.describe(s, 40).endsWith("…"), "reason is truncated to the limit");
        check(GrimHoneypot.describe(new GrimHoneypot.Summary(0, 0, List.of(), "", "", null), 300).equals("GrimAC honeypot, 0 s observed, 0 flags"), "reason with nothing observed");

        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
