package dev.zeffut.flashbackserver.clip;

import dev.zeffut.flashbackserver.format.ReplayAction;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Two-segment keyframe rolling clip buffer.
 *
 * <p>Keeps at most two {@link Segment}s. Each segment starts with a dynamic keyframe
 * (the world-state snapshot at the beginning of that window) and accumulates completed
 * per-tick frames. After {@code windowTicks} ticks have been committed to the current
 * segment, {@link #needsKeyframe()} returns {@code true} so the caller can supply a fresh
 * keyframe via {@link #setKeyframe}, starting a new segment (oldest dropped when a third
 * would be added). This guarantees at least one full window of frames is always accessible
 * with an exact starting keyframe.
 *
 * <p>Thread-safe: a single {@link ReentrantLock} guards all mutable state.
 */
public final class ClipBuffer {
    static final String GAME_PACKET_ACTION = "flashback:action/game_packet";
    static final String NEXT_TICK_ACTION   = "flashback:action/next_tick";

    /** Immutable description of one rolling window: keyframe + completed tick frames. */
    private record Segment(List<ReplayAction> keyframe, Deque<List<ReplayAction>> frames) {}

    public static final long DEFAULT_MAX_SEGMENT_BYTES = 32L * 1024 * 1024;
    private static final long MIN_SEGMENT_BYTES = 1024L * 1024;
    private static final int MAX_WINDOW_SECONDS = 3600;

    private final int windowTicks;
    private final long maxSegmentBytes;

    /** At most 2 segments, oldest first. */
    private final Deque<Segment> segments = new ArrayDeque<>(2);

    /** Packets accumulated since the last onTick() (in-progress frame). */
    private List<ReplayAction> current = new ArrayList<>();

    /** Ticks committed to the current (newest) segment since its keyframe was set. */
    private int ticksInCurrentSegment = 0;
    private long bytesInCurrentSegment = 0;

    private final ReentrantLock lock = new ReentrantLock();

    // ── Constructors ──────────────────────────────────────────────────────────

    /** @param windowSeconds clip length in seconds (×20 ticks/second). */
    public ClipBuffer(int windowSeconds) {
        this(windowSeconds, DEFAULT_MAX_SEGMENT_BYTES);
    }

    /**
     * @param windowSeconds clip length in seconds, clamped to 1..3600
     * @param maxSegmentBytes maximum packet payload bytes retained in one keyframe segment
     */
    public ClipBuffer(int windowSeconds, long maxSegmentBytes) {
        this.windowTicks = Math.min(MAX_WINDOW_SECONDS, Math.max(1, windowSeconds)) * 20;
        this.maxSegmentBytes = Math.max(MIN_SEGMENT_BYTES, maxSegmentBytes);
    }

    /** Package-private: construct with an explicit tick window (tests). */
    static ClipBuffer ofTicks(int windowTicks) {
        return new ClipBuffer(windowTicks, false);
    }

    /** Private constructor used by {@link #ofTicks}. The boolean param just disambiguates. */
    private ClipBuffer(int windowTicks, @SuppressWarnings("unused") boolean raw) {
        this.windowTicks = Math.max(1, windowTicks);
        this.maxSegmentBytes = DEFAULT_MAX_SEGMENT_BYTES;
    }

    // ── Mutation (Netty / region thread) ─────────────────────────────────────

    /**
     * Appends a raw packet to the in-progress frame.
     * Silently ignored if no keyframe has been set yet (clips require a keyframe to render).
     */
    public void onPacket(byte[] idAndPayload) {
        lock.lock();
        try {
            if (segments.isEmpty()) return; // no keyframe yet — ignore
            current.add(new ReplayAction(GAME_PACKET_ACTION, idAndPayload));
            bytesInCurrentSegment += idAndPayload.length;
        } finally { lock.unlock(); }
    }

    /**
     * Finalises the in-progress frame and appends it to the current segment.
     * No-op if no keyframe has been set yet.
     */
    public boolean onTick() {
        lock.lock();
        try {
            if (segments.isEmpty()) return false; // no keyframe yet — ignore
            segments.peekLast().frames().addLast(current);
            current = new ArrayList<>();
            ticksInCurrentSegment++;
            if (ticksInCurrentSegment >= windowTicks * 2L
                    || bytesInCurrentSegment >= maxSegmentBytes * 2L) {
                segments.clear();
                ticksInCurrentSegment = 0;
                bytesInCurrentSegment = 0;
                return true;
            }
            return false;
        } finally { lock.unlock(); }
    }

    /** Appends a synthetic Flashback action to the current tick. */
    public void onAction(ReplayAction action) {
        lock.lock();
        try {
            if (segments.isEmpty()) return;
            current.add(action);
            bytesInCurrentSegment += action.payload().length;
        } finally { lock.unlock(); }
    }

    // ── Keyframe management (region thread) ──────────────────────────────────

    /**
     * Returns {@code true} when a new keyframe is required:
     * either no segment exists yet, or the current segment has accumulated
     * {@code windowTicks} completed frames.
     */
    public boolean needsKeyframe() {
        lock.lock();
        try {
            return segments.isEmpty() || ticksInCurrentSegment >= windowTicks
                    || bytesInCurrentSegment >= maxSegmentBytes;
        } finally { lock.unlock(); }
    }

    /**
     * Starts a new segment with the provided dynamic keyframe.
     * Keeps at most 2 segments — the oldest is dropped when a third would be added.
     * Resets {@code ticksInCurrentSegment} to 0.
     *
     * @param dynamicKeyframe snapshot of dynamic world state at the start of this window
     */
    public void setKeyframe(List<ReplayAction> dynamicKeyframe) {
        lock.lock();
        try {
            if (segments.size() >= 2) segments.removeFirst(); // keep ≤ 2
            segments.addLast(new Segment(List.copyOf(dynamicKeyframe), new ArrayDeque<>()));
            current = new ArrayList<>();
            ticksInCurrentSegment = 0;
            bytesInCurrentSegment = 0;
        } finally { lock.unlock(); }
    }

    /** Returns true once at least one keyframe segment exists. */
    public boolean hasKeyframe() {
        lock.lock();
        try { return !segments.isEmpty(); }
        finally { lock.unlock(); }
    }

    // ── Clip read-out (command thread) ───────────────────────────────────────

    /**
     * Returns the dynamic keyframe of the <em>oldest</em> retained segment.
     * This is the starting world-state for the clip.
     * Returns an empty list if no segment has been seeded yet.
     */
    public List<ReplayAction> clipSnapshotActions() {
        lock.lock();
        try {
            if (segments.isEmpty()) return List.of();
            return segments.peekFirst().keyframe();
        } finally { lock.unlock(); }
    }

    /**
     * Builds the ordered stream of replay actions covering all retained segments.
     *
     * <p>For each segment (oldest → newest), for each completed frame:
     * emits the recorded actions for each tick, then a {@code next_tick} action.
     * Finally appends any in-progress {@code current} actions
     * (no trailing {@code next_tick}).
     */
    public List<ReplayAction> clipStreamActions() {
        lock.lock();
        try {
            List<ReplayAction> actions = new ArrayList<>();
            for (Segment seg : segments) {
                for (List<ReplayAction> frame : seg.frames()) {
                    for (ReplayAction action : frame) actions.add(action);
                    actions.add(new ReplayAction(NEXT_TICK_ACTION, new byte[0]));
                }
            }
            for (ReplayAction action : current) actions.add(action);
            return actions;
        } finally { lock.unlock(); }
    }

    /**
     * Returns the number of {@code next_tick} actions that would appear in
     * {@link #clipStreamActions()} — i.e. the total completed frames across all retained segments.
     */
    public int clipTickCount() {
        lock.lock();
        try {
            int count = 0;
            for (Segment seg : segments) count += seg.frames().size();
            return count;
        } finally { lock.unlock(); }
    }

    /** An atomically-captured clip: snapshot keyframe, stream actions, and tick count, all consistent. */
    public record ClipData(List<ReplayAction> snapshot, List<ReplayAction> stream, int tickCount) {}

    /**
     * Captures the snapshot keyframe, the stream actions, and the tick count under a SINGLE lock
     * acquisition, so a concurrent {@link #setKeyframe} rotation cannot tear them apart (which would
     * misalign the snapshot with the first emitted frame or the declared tick count). Callers writing
     * a clip file should use this rather than the three separate accessors.
     */
    public ClipData captureClip() {
        lock.lock();
        try {
            List<ReplayAction> snapshot = segments.isEmpty() ? List.of() : segments.peekFirst().keyframe();
            List<ReplayAction> stream = new ArrayList<>();
            int ticks = 0;
            for (Segment seg : segments) {
                for (List<ReplayAction> frame : seg.frames()) {
                    for (ReplayAction action : frame) stream.add(action);
                    stream.add(new ReplayAction(NEXT_TICK_ACTION, new byte[0]));
                    ticks++;
                }
            }
            for (ReplayAction action : current) stream.add(action);
            return new ClipData(snapshot, stream, ticks);
        } finally { lock.unlock(); }
    }
}
