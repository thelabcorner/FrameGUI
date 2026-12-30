package com.thelabcorner.svgstream.api;

/**
 * Entry point of the ImageFrameSvgStream add-on. Obtain via the Bukkit
 * ServicesManager ({@code SvgStreamApi.class}) or
 * {@code SvgStreamPlugin.getInstance().getApi()}.
 *
 * <p>This API is crash-agnostic: it streams caller-supplied frames onto
 * ImageFrame animated maps. It knows nothing about games, outcomes, or
 * economy.</p>
 */
public interface SvgStreamApi {
    StreamHandle open(StreamConfig config);

    default StreamHandle open(final String name, final int tilesX, final int tilesY) {
        return open(StreamConfig.of(name, tilesX, tilesY));
    }
}
