package com.thelabcorner.svgstream.stream;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Pure pacing + accounting for one stream producer. No Bukkit types:
 * unit-testable with a fake clock.
 *
 * <p>Backpressure model: the producer wakes frequently, but a frame is
 * only generated when the pacing gate opens. Wakeups that find the gate
 * closed are counted as dropped/coalesced — frames are never queued
 * unboundedly; the newest source state always wins.</p>
 */
public final class FramePacer {

    private static final long WINDOW_MS = 2000;

    private int targetFps;
    private boolean paused;
    private long lastAcquireMs = -1;
    private long generated;
    private long appended;
    private long skippedWakeups;
    private final Deque<Long> appendTimes = new ArrayDeque<>();

    public FramePacer(final int targetFps) {
        this.targetFps = clampFps(targetFps);
    }

    private static int clampFps(final int fps) {
        return Math.max(1, Math.min(20, fps));
    }

    public synchronized void setTargetFps(final int fps) {
        this.targetFps = clampFps(fps);
    }

    public synchronized int getTargetFps() {
        return targetFps;
    }

    public synchronized void setPaused(final boolean paused) {
        this.paused = paused;
        if (!paused) {
            lastAcquireMs = -1; // generate immediately on resume
        }
    }

    public synchronized boolean isPaused() {
        return paused;
    }

    /** True when a frame should be generated now; records the generation. */
    public synchronized boolean tryAcquire(final long nowMs) {
        if (paused) {
            return false;
        }
        if (lastAcquireMs >= 0 && nowMs - lastAcquireMs < 1000L / targetFps) {
            skippedWakeups++;
            return false;
        }
        lastAcquireMs = nowMs;
        generated++;
        return true;
    }

    public synchronized void recordAppended(final long nowMs) {
        appended++;
        appendTimes.addLast(nowMs);
        prune(nowMs);
    }

    /** Appended frames/second over the trailing window (or since first append). */
    public synchronized double deliveredFps(final long nowMs) {
        prune(nowMs);
        if (appendTimes.isEmpty()) {
            return 0;
        }
        long first = appendTimes.peekFirst();
        long spanMs = Math.max(1, Math.min(WINDOW_MS, nowMs - first));
        // When the window is full (span == WINDOW_MS) this is count/2s; early on
        // it normalizes by elapsed time since the first append.
        return appendTimes.size() * 1000.0 / spanMs;
    }

    private void prune(final long nowMs) {
        long cutoff = nowMs - WINDOW_MS;
        while (!appendTimes.isEmpty() && appendTimes.peekFirst() < cutoff) {
            appendTimes.pollFirst();
        }
    }

    public synchronized long getGenerated() {
        return generated;
    }

    public synchronized long getAppended() {
        return appended;
    }

    public synchronized long getSkippedWakeups() {
        return skippedWakeups;
    }
}
