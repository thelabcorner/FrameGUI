package com.thelabcorner.svgstream.api;

/**
 * A rectangular interactive button in SVG image coordinates (pixels, y down
 * from the top of the wall image). Bounds are half-open: a point {@code (px,
 * pyTop)} is inside when {@code x0 <= px < x1 && y0 <= pyTop < y1}.
 *
 * @param id  unique (per stream) button identifier used by enable/disable and events
 * @param x0  left edge (inclusive), pixels from the wall's left edge
 * @param y0  top edge (inclusive), pixels from the wall's top edge
 * @param x1  right edge (exclusive), pixels from the wall's left edge
 * @param y1  bottom edge (exclusive), pixels from the wall's top edge
 */
public record UiButton(String id, int x0, int y0, int x1, int y1) {

    public UiButton {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("button id must not be blank");
        if (x0 < 0 || y0 < 0) throw new IllegalArgumentException("button origin must be >= 0");
        if (x1 <= x0) throw new IllegalArgumentException("button x1 must be > x0");
        if (y1 <= y0) throw new IllegalArgumentException("button y1 must be > y0");
    }

    /** Half-open containment test in SVG pixel coordinates. */
    public boolean contains(final int px, final int pyTop) {
        return px >= x0 && px < x1 && pyTop >= y0 && pyTop < y1;
    }

    /** Horizontal center in pixels (may be a .5 value for odd widths). */
    public double centerX() {
        return (x0 + x1) / 2.0;
    }

    /** Vertical center in pixels (may be a .5 value for odd heights). */
    public double centerY() {
        return (y0 + y1) / 2.0;
    }
}
