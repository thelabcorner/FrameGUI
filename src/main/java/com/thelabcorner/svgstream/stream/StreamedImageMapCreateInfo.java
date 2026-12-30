package com.thelabcorner.svgstream.stream;

import com.loohp.imageframe.objectholders.DitheringType;
import com.loohp.imageframe.objectholders.ImageMapCreateInfo;
import com.loohp.imageframe.objectholders.ImageMapManager;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.UUID;

/** Create info for {@link StreamedImageMap}; mirrors ImageFrame's NonUpdatable info. */
public final class StreamedImageMapCreateInfo extends ImageMapCreateInfo {

    private final BufferedImage[] images;
    private final List<Integer> mapIds;
    private final int maxSegmentFrames;

    public StreamedImageMapCreateInfo(
            final ImageMapManager manager,
            final String name,
            final BufferedImage[] images,
            final List<Integer> mapIds,
            final int width,
            final int height,
            final DitheringType ditheringType,
            final UUID creator
    ) {
        this(manager, name, images, mapIds, width, height, ditheringType, creator,
                StreamedImageMap.DEFAULT_MAX_SEGMENT_FRAMES);
    }

    public StreamedImageMapCreateInfo(
            final ImageMapManager manager,
            final String name,
            final BufferedImage[] images,
            final List<Integer> mapIds,
            final int width,
            final int height,
            final DitheringType ditheringType,
            final UUID creator,
            final int maxSegmentFrames
    ) {
        super(manager, name, width, height, ditheringType, creator);
        this.images = images;
        this.mapIds = mapIds;
        this.maxSegmentFrames = Math.max(16, Math.min(5000, maxSegmentFrames));
    }

    public BufferedImage[] getImages() {
        return images;
    }

    public List<Integer> getMapIds() {
        return mapIds;
    }

    /** Retained frames per segment for the underlying store (ring bound). */
    public int getMaxSegmentFrames() {
        return maxSegmentFrames;
    }
}
