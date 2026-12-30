package com.thelabcorner.svgstream.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamConfigUiTest {

    @Test
    void hiddenByDefaultEverywhere() {
        StreamConfig of = StreamConfig.of("x", 4, 3);
        assertFalse(of.interactionEnabled());
        assertFalse(of.crosshairByDefault());
        assertEquals(6.0, of.maxInteractDistance(), 1e-9);
        assertEquals(500L, of.clickDebounceMs());
        assertFalse(of.activateOnLeftClick());

        StreamConfig five = new StreamConfig("x", 4, 3, 12, 300);
        assertFalse(five.interactionEnabled());
        assertFalse(five.crosshairByDefault());
        assertEquals(6.0, five.maxInteractDistance(), 1e-9);
        assertEquals(500L, five.clickDebounceMs());
        assertFalse(five.activateOnLeftClick());
        assertTrue(five.fixedFrames());
        assertTrue(five.persistentFrames());

        StreamConfig seven = new StreamConfig("x", 4, 3, 12, 300, false, false);
        assertFalse(seven.interactionEnabled());
        assertFalse(seven.crosshairByDefault());
        assertEquals(6.0, seven.maxInteractDistance(), 1e-9);
        assertEquals(500L, seven.clickDebounceMs());
        assertFalse(seven.activateOnLeftClick());
        assertFalse(seven.fixedFrames());
        assertFalse(seven.persistentFrames());
    }

    @Test
    void clamps() {
        assertEquals(6.0, canonical(Double.NaN, 500).maxInteractDistance(), 1e-9);
        assertEquals(1.0, canonical(0.5, 500).maxInteractDistance(), 1e-9);
        assertEquals(32.0, canonical(100.0, 500).maxInteractDistance(), 1e-9);
        assertEquals(12.5, canonical(12.5, 500).maxInteractDistance(), 1e-9);
        assertEquals(0L, canonical(6.0, -5).clickDebounceMs());
        assertEquals(2000L, canonical(6.0, 9999).clickDebounceMs());
        assertEquals(250L, canonical(6.0, 250).clickDebounceMs());
    }

    @Test
    void explicitValuesPassThrough() {
        StreamConfig c = new StreamConfig("x", 4, 3, 12, 300, true, true,
                true, true, 8.0, 0L, true);
        assertTrue(c.interactionEnabled());
        assertTrue(c.crosshairByDefault());
        assertEquals(8.0, c.maxInteractDistance(), 1e-9);
        assertEquals(0L, c.clickDebounceMs());
        assertTrue(c.activateOnLeftClick());
    }

    private static StreamConfig canonical(final double maxDist, final long debounce) {
        return new StreamConfig("x", 4, 3, 12, 300, true, true,
                false, false, maxDist, debounce, false);
    }
}
