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
        super(manager, name, width, height, ditheringType, creator);
        this.images = images;
        this.mapIds = mapIds;
    }

    public BufferedImage[] getImages() {
        return images;
    }

    public List<Integer> getMapIds() {
        return mapIds;
    }
}
