package com.thelabcorner.svgstream.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UiButtonTest {

    @Test
    void containsHalfOpen() {
        UiButton b = new UiButton("a", 10, 20, 30, 40);
        assertTrue(b.contains(10, 20));   // top-left inclusive
        assertTrue(b.contains(29, 39));   // bottom-right minus one inclusive
        assertFalse(b.contains(30, 20));  // right edge exclusive
        assertFalse(b.contains(10, 40));  // bottom edge exclusive
        assertFalse(b.contains(9, 20));
        assertFalse(b.contains(10, 19));
    }

    @Test
    void centers() {
        UiButton b = new UiButton("a", 10, 20, 30, 40);
        assertEquals(20.0, b.centerX(), 1e-9);
        assertEquals(30.0, b.centerY(), 1e-9);
        UiButton odd = new UiButton("o", 0, 0, 3, 5);
        assertEquals(1.5, odd.centerX(), 1e-9);
        assertEquals(2.5, odd.centerY(), 1e-9);
    }

    @Test
    void validation() {
        assertThrows(IllegalArgumentException.class, () -> new UiButton(null, 0, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new UiButton(" ", 0, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new UiButton("a", -1, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new UiButton("a", 0, -1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new UiButton("a", 5, 0, 5, 1));
        assertThrows(IllegalArgumentException.class, () -> new UiButton("a", 0, 5, 1, 5));
    }
}
