package com.thelabcorner.svgstream.api;

/**
 * Immutable stream configuration.
 *
 * @param name           human-readable stream name (map name in ImageFrame)
 * @param tilesX         wall width in map tiles (each 128x128)
 * @param tilesY         wall height in map tiles
 * @param generationFps  producer generation rate (playback swapping itself
 *                       runs at server-tick rate via ImageFrame; generation
 *                       is the content rate). Clamped to [1, 20].
 * @param maxSegmentFrames retained frames per segment (ring bound)
 * @param fixedFrames      place managed frames as fixed (unrotatable by players)
 * @param persistentFrames placed frames survive server restarts (default true;
 *                         STEMCraft-style runtime-only displays use false)
 */
public record StreamConfig(String name, int tilesX, int tilesY, int generationFps, int maxSegmentFrames,
                           boolean fixedFrames, boolean persistentFrames) {

    public StreamConfig {
        if (name == null || name.isBlank()) name = "SvgStream";
        tilesX = Math.max(1, Math.min(16, tilesX));
        tilesY = Math.max(1, Math.min(16, tilesY));
        generationFps = Math.max(1, Math.min(20, generationFps));
        maxSegmentFrames = Math.max(16, Math.min(5000, maxSegmentFrames));
    }

    public StreamConfig(final String name, final int tilesX, final int tilesY, final int generationFps, final int maxSegmentFrames) {
        this(name, tilesX, tilesY, generationFps, maxSegmentFrames, true, true);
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
