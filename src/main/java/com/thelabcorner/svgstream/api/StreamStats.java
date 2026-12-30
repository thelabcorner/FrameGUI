package com.thelabcorner.svgstream.api;

/**
 * Measured stream performance snapshot.
 *
 * @param requestedFps      configured generation fps for the current segment
 * @param deliveredFps      appended frames/sec over the trailing 2s window
 * @param generatedFrames   frames produced by the producer since open
 * @param appendedFrames    frames appended to the segment store since open
 * @param droppedFrames     producer wakeups skipped by pacing (coalesced; the
 *                          newest frame wins — frames are never queued unboundedly)
 * @param segmentFrames     frames currently retained in the segment ring
 * @param segmentGeneration increments per segment begin
 * @param lastAppendMs      wall-clock cost of the last append (render excluded)
 * @param running           producer running
 * @param paused            producer paused
 * @param wallReady         ImageFrame map created and attached
 * @param imageIndex        ImageFrame storage index, or -1 when not created
 */
public record StreamStats(
        String name,
        int requestedFps,
        double deliveredFps,
        long generatedFrames,
        long appendedFrames,
        long droppedFrames,
        int segmentFrames,
        long segmentGeneration,
        double lastAppendMs,
        boolean running,
        boolean paused,
        boolean wallReady,
        int imageIndex
) {
}
