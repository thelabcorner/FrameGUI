package com.thelabcorner.svgstream.stream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FramePacerTest {

    @Test
    void pacingGateAndAccounting() {
        FramePacer pacer = new FramePacer(10); // 100ms interval
        assertTrue(pacer.tryAcquire(0));
        assertFalse(pacer.tryAcquire(50));
        assertTrue(pacer.tryAcquire(100));
        assertFalse(pacer.tryAcquire(199));
        assertTrue(pacer.tryAcquire(200));
        assertEquals(3, pacer.getGenerated());
        assertEquals(2, pacer.getSkippedWakeups());

        pacer.recordAppended(0);
        pacer.recordAppended(100);
        pacer.recordAppended(200);
        assertEquals(3, pacer.getAppended());
        double fps = pacer.deliveredFps(200);
        System.out.printf("PERF pacer deliveredFps=%s%n", fps);
        assertTrue(fps > 8, "deliveredFps expected >8, got " + fps);
        // Long after the appends, the trailing window drains.
        assertTrue(pacer.deliveredFps(10_000) < 2, "stale window should decay");
    }

    @Test
    void pauseBlocksAndResumeReleasesImmediately() {
        FramePacer pacer = new FramePacer(10);
        assertTrue(pacer.tryAcquire(0));
        pacer.setPaused(true);
        assertFalse(pacer.tryAcquire(10_000));
        pacer.setPaused(false);
        assertTrue(pacer.tryAcquire(10_001), "resume must generate immediately");
    }

    @Test
    void targetFpsClamped() {
        FramePacer pacer = new FramePacer(100);
        assertEquals(20, pacer.getTargetFps());
        pacer.setTargetFps(0);
        assertEquals(1, pacer.getTargetFps());
    }
}
