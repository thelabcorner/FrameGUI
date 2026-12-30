package com.thelabcorner.svgstream.api;

import java.awt.image.BufferedImage;

/**
 * Pull-model frame provider, invoked on the stream's producer thread at
 * the configured generation rate. Implementations must be thread-safe
 * with respect to their own state publication (typically an
 * {@code AtomicReference} of game state) and must return {@code null}
 * when no new frame is available yet (producer then repeats/clamps).
 */
@FunctionalInterface
public interface FrameSource {
    BufferedImage render(long nowMs) throws Exception;
}
