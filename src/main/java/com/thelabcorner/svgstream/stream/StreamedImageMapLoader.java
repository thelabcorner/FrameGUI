package com.thelabcorner.svgstream.stream;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.loohp.imageframe.libs.net.kyori.adventure.key.Key;
import com.loohp.imageframe.objectholders.DitheringType;
import com.loohp.imageframe.objectholders.ImageMapLoader;
import com.loohp.imageframe.objectholders.ImageMapLoaderPriority;
import com.loohp.imageframe.objectholders.ImageMapManager;
import com.loohp.imageframe.objectholders.LazyMappedBufferedImage;
import com.loohp.imageframe.objectholders.StandardLazyMappedBufferedImage;
import com.loohp.imageframe.utils.FutureUtils;
import com.loohp.imageframe.utils.MapUtils;
import org.bukkit.World;
import org.bukkit.map.MapCursor;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Loader for {@link StreamedImageMap}. Mirrors ImageFrame's
 * {@code NonUpdatableStaticImageMapLoader} storage format.
 *
 * <p>Note the shaded Adventure {@code Key} type: ImageFrame shades Kyori
 * into {@code com.loohp.imageframe.libs.*} in its published jar, and its
 * public loader API signatures use that shaded type.</p>
 */
public final class StreamedImageMapLoader extends ImageMapLoader<StreamedImageMap, StreamedImageMapCreateInfo> {

    private static final Key IDENTIFIER = Key.key("crash", "live_wall");

    @Override
    public Key getIdentifier() {
        return IDENTIFIER;
    }

    @Override
    public Class<StreamedImageMap> getImageMapClass() {
        return StreamedImageMap.class;
    }

    @Override
    public Class<StreamedImageMapCreateInfo> getImageMapCreateInfoClass() {
        return StreamedImageMapCreateInfo.class;
    }

    @Override
    public List<String> getExtraPermissions() {
        return Collections.emptyList();
    }

    @Override
    public boolean isSupported(final String imageType) {
        return false;
    }

    @Override
    public ImageMapLoaderPriority getPriority(final String imageType) {
        return ImageMapLoaderPriority.LOWEST;
    }

    @Override
    public Future<StreamedImageMap> create(final StreamedImageMapCreateInfo createInfo) throws Exception {
        World world = MapUtils.getMainWorld();
        int width = createInfo.getWidth();
        int height = createInfo.getHeight();
        int mapsCount = width * height;
        BufferedImage[] images = createInfo.getImages();
        List<Integer> requestedIds = createInfo.getMapIds();
        if (images != null && images.length != mapsCount) {
            throw new IllegalArgumentException("images length not the same as width * height");
        }
        List<Future<MapView>> mapViewsFuture = new ArrayList<>(mapsCount);
        List<Map<String, MapCursor>> markers = new ArrayList<>(mapsCount);
        for (int i = 0; i < mapsCount; i++) {
            if (requestedIds == null) {
                mapViewsFuture.add(MapUtils.createMap(world));
            } else {
                mapViewsFuture.add(MapUtils.getMapOrCreateMissing(world, requestedIds.get(i)));
            }
            markers.add(new ConcurrentHashMap<>());
        }
        List<MapView> mapViews = new ArrayList<>(mapsCount);
        List<Integer> mapIds = new ArrayList<>(mapsCount);
        for (Future<MapView> future : mapViewsFuture) {
            try {
                MapView mapView = future.get();
                FutureUtils.callSyncMethod(() -> {
                    for (MapRenderer renderer : mapView.getRenderers()) {
                        mapView.removeRenderer(renderer);
                    }
                }).get();
                mapViews.add(mapView);
                mapIds.add(mapView.getId());
            } catch (InterruptedException | ExecutionException e) {
                throw new RuntimeException(e);
            }
        }
        BufferedImage[] tiles = new BufferedImage[mapsCount];
        for (int i = 0; i < mapsCount; i++) {
            tiles[i] = images != null && images[i] != null ? images[i] : blankTile();
        }
        StreamedImageMap map = new StreamedImageMap(createInfo.getManager(), this, -1, createInfo.getName(),
                tiles, mapViews, mapIds, markers, width, height,
                createInfo.getDitheringType(), createInfo.getCreator(),
                Collections.emptyMap(), System.currentTimeMillis(), createInfo.getMaxSegmentFrames());
        return FutureUtils.callAsyncMethod(() -> {
            FutureUtils.callSyncMethod(() -> {
                for (int i = 0; i < mapViews.size(); i++) {
                    mapViews.get(i).addRenderer(new StreamedImageMap.StreamedRenderer(map, i));
                }
            }).get();
            map.update(false);
            return map;
        });
    }

    @Override
    public Future<StreamedImageMap> load(final ImageMapManager manager, final JsonObject json) throws Exception {
        int imageIndex = json.get("index").getAsInt();
        String name = json.has("name") ? json.get("name").getAsString() : "Unnamed";
        int width = json.get("width").getAsInt();
        int height = json.get("height").getAsInt();
        DitheringType ditheringType = DitheringType.fromName(json.has("ditheringType") ? json.get("ditheringType").getAsString() : null);
        long creationTime = json.get("creationTime").getAsLong();
        UUID creator = UUID.fromString(json.get("creator").getAsString());
        Map<UUID, com.loohp.imageframe.objectholders.ImageMapAccessPermissionType> hasAccess;
        if (json.has("hasAccess")) {
            JsonObject accessJson = json.get("hasAccess").getAsJsonObject();
            hasAccess = new HashMap<>(accessJson.size());
            for (Map.Entry<String, JsonElement> entry : accessJson.entrySet()) {
                hasAccess.put(UUID.fromString(entry.getKey()),
                        com.loohp.imageframe.objectholders.ImageMapAccessPermissionType.valueOf(entry.getValue().getAsString().toUpperCase()));
            }
        } else {
            hasAccess = Collections.emptyMap();
        }
        JsonArray mapDataJson = json.get("mapdata").getAsJsonArray();
        World world = MapUtils.getMainWorld();
        List<Future<MapView>> mapViewsFuture = new ArrayList<>(mapDataJson.size());
        BufferedImage[] tiles = new BufferedImage[mapDataJson.size()];
        List<Map<String, MapCursor>> markers = new ArrayList<>(mapDataJson.size());
        int i = 0;
        for (JsonElement dataJson : mapDataJson) {
            JsonObject jsonObject = dataJson.getAsJsonObject();
            if (jsonObject.has("mapid")) {
                mapViewsFuture.add(MapUtils.getMapOrCreateMissing(world, jsonObject.get("mapid").getAsInt()));
            } else {
                mapViewsFuture.add(MapUtils.createMap(world));
            }
            try {
                LazyMappedBufferedImage lazy = StandardLazyMappedBufferedImage.fromSource(
                        manager.getStorage().getSource(imageIndex, jsonObject.get("image").getAsString()));
                tiles[i] = lazy.get();
            } catch (Exception e) {
                tiles[i] = blankTile();
            }
            Map<String, MapCursor> mapCursors = new ConcurrentHashMap<>();
            if (jsonObject.has("markers")) {
                for (JsonElement element : jsonObject.get("markers").getAsJsonArray()) {
                    JsonObject markerData = element.getAsJsonObject();
                    MapCursor cursor = new MapCursor(
                            markerData.get("x").getAsByte(),
                            markerData.get("y").getAsByte(),
                            markerData.get("direction").getAsByte(),
                            MapCursor.Type.valueOf(markerData.get("type").getAsString().toUpperCase()),
                            markerData.get("visible").getAsBoolean(),
                            markerData.has("caption") && !markerData.get("caption").isJsonNull() ? markerData.get("caption").getAsString() : null);
                    mapCursors.put(markerData.get("name").getAsString(), cursor);
                }
            }
            markers.add(mapCursors);
            i++;
        }
        List<MapView> mapViews = new ArrayList<>(mapViewsFuture.size());
        List<Integer> mapIds = new ArrayList<>(mapViewsFuture.size());
        for (Future<MapView> future : mapViewsFuture) {
            MapView mapView = future.get();
            mapViews.add(mapView);
            mapIds.add(mapView.getId());
        }
        StreamedImageMap map = new StreamedImageMap(manager, this, imageIndex, name, tiles, mapViews, mapIds,
                markers, width, height, ditheringType, creator, hasAccess, creationTime,
                json.has("maxSegmentFrames") ? json.get("maxSegmentFrames").getAsInt()
                        : StreamedImageMap.DEFAULT_MAX_SEGMENT_FRAMES);
        return FutureUtils.callSyncMethod(() -> {
            for (int u = 0; u < mapViews.size(); u++) {
                MapView mapView = mapViews.get(u);
                for (MapRenderer renderer : mapView.getRenderers()) {
                    mapView.removeRenderer(renderer);
                }
                mapView.addRenderer(new StreamedImageMap.StreamedRenderer(map, u));
            }
            return map;
        });
    }

    static BufferedImage blankTile() {
        BufferedImage image = new BufferedImage(MapUtils.MAP_WIDTH, MapUtils.MAP_WIDTH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new java.awt.Color(0xFF141824, true));
        g.fillRect(0, 0, image.getWidth(), image.getHeight());
        g.dispose();
        return image;
    }
}
