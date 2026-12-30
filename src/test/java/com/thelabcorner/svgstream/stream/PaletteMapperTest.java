package com.thelabcorner.svgstream.stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression guard for the smoke-test watchdog deadlock: the exact-RGB
 * cache must saturate gracefully (insertion cap) instead of probing
 * forever once full.
 */
class PaletteMapperTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void saturatingCacheStillTerminates() {
        PaletteMapper mapper = new PaletteMapper();
        Random random = new Random(42);
        int n = 200_000;
        int[] px = new int[n];
        for (int i = 0; i < n; i++) {
            px[i] = 0xFF000000 | random.nextInt(0x1000000);
        }
        long t0 = System.nanoTime();
        byte[] out = mapper.mapRegion(px, 0, n, n, 1);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("PERF palette saturation: %d distinct-ish colors mapped in %d ms%n", n, ms);
        assertTrue(out.length == n);
        assertTrue(ms < 20_000, "mapping 200k colors took " + ms + "ms (expected bounded, cache-capped)");
    }
}
