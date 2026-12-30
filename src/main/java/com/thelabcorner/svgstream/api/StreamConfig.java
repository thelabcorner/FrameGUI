package com.thelabcorner.svgstream.api;

/**
 * Immutable stream configuration.
 *
 * @param name                human-readable stream name (map name in ImageFrame)
 * @param tilesX              wall width in map tiles (each 128x128)
 * @param tilesY              wall height in map tiles
 * @param generationFps       producer generation rate (playback swapping itself
 *                            runs at server-tick rate via ImageFrame; generation
 *                            is the content rate). Clamped to [1, 20].
 * @param maxSegmentFrames    retained frames per segment (ring bound)
 * @param fixedFrames         place managed frames as fixed (unrotatable by players)
 * @param persistentFrames    placed frames survive server restarts (default true;
 *                            STEMCraft-style runtime-only displays use false)
 * @param interactionEnabled  master gate for the interactive UI (aimed crosshair +
 *                            button activation). Default false: hidden by default.
 * @param crosshairByDefault  per-player default when no override is set (only
 *                            effective with interactionEnabled). Default false.
 * @param maxInteractDistance max eye-ray distance for hover/activation, in blocks.
 *                            Clamped to [1, 32]; NaN becomes 6. Default 6.
 * @param clickDebounceMs     minimum interval between activations of the same
 *                            button by the same player. Clamped to [0, 2000].
 *                            Default 500.
 * @param activateOnLeftClick also activate buttons on left-click (right-click
 *                            always activates). Default false.
 */
public record StreamConfig(String name, int tilesX, int tilesY, int generationFps, int maxSegmentFrames,
                           boolean fixedFrames, boolean persistentFrames,
                           boolean interactionEnabled, boolean crosshairByDefault,
                           double maxInteractDistance, long clickDebounceMs,
                           boolean activateOnLeftClick) {

    public StreamConfig {
        if (name == null || name.isBlank()) name = "SvgStream";
        tilesX = Math.max(1, Math.min(16, tilesX));
        tilesY = Math.max(1, Math.min(16, tilesY));
        generationFps = Math.max(1, Math.min(20, generationFps));
        maxSegmentFrames = Math.max(16, Math.min(5000, maxSegmentFrames));
        if (Double.isNaN(maxInteractDistance)) {
            maxInteractDistance = 6.0;
        } else {
            maxInteractDistance = Math.max(1.0, Math.min(32.0, maxInteractDistance));
        }
        clickDebounceMs = Math.max(0L, Math.min(2000L, clickDebounceMs));
    }

    public StreamConfig(final String name, final int tilesX, final int tilesY, final int generationFps, final int maxSegmentFrames) {
        this(name, tilesX, tilesY, generationFps, maxSegmentFrames, true, true,
                false, false, 6.0, 500L, false);
    }

    public StreamConfig(final String name, final int tilesX, final int tilesY, final int generationFps,
                        final int maxSegmentFrames, final boolean fixedFrames, final boolean persistentFrames) {
        this(name, tilesX, tilesY, generationFps, maxSegmentFrames, fixedFrames, persistentFrames,
                false, false, 6.0, 500L, false);
    }

    public static StreamConfig of(final String name, final int tilesX, final int tilesY) {
        return new StreamConfig(name, tilesX, tilesY, 12, 300, true, true);
    }

    public int widthPx() {
        return tilesX * 128;
    }

    public int heightPx() {
        return tilesY * 128;
    }
}
