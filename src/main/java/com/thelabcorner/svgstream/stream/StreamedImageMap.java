package com.thelabcorner.svgstream.stream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.loohp.imageframe.api.events.ImageMapUpdatedEvent;
import com.loohp.imageframe.objectholders.DitheringType;
import com.loohp.imageframe.objectholders.ImageMap;
import com.loohp.imageframe.objectholders.ImageMapAccessPermissionType;
import com.loohp.imageframe.objectholders.ImageMapLoader;
import com.loohp.imageframe.objectholders.ImageMapManager;
import com.loohp.imageframe.objectholders.LazyMappedBufferedImage;
import com.loohp.imageframe.objectholders.MapPacketSentCallback;
import com.loohp.imageframe.objectholders.MutablePair;
import com.loohp.imageframe.objectholders.StandardLazyMappedBufferedImage;
import com.loohp.imageframe.storage.ImageFrameStorage;
import com.loohp.imageframe.utils.MapUtils;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.map.MapCursor;
import org.bukkit.map.MapView;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * A live ImageFrame map backed by ImageFrame's native animated-map
 * pipeline.
 *
 * <p>Frames are produced ahead by the wall display into a bounded
 * {@link SegmentFrameStore} (one segment per act). Each distinct tile
 * content gets one fake map id; unchanged tiles reuse the previous
 * frame's fake id. {@code AnimatedFakeMapManager} then swaps fake ids
 * in item frames at server-tick rate with tiny fake-item packets —
 * full 16 KB tile data is sent only once per fake id per player via
 * {@link #sendAnimationFakeMaps}, through ImageFrame's rate-limited
 * queue. Playback freezes on the last frame when the producer falls
 * behind (manager skips negative ids; our position clamps to the latest
 * generated frame).</p>
 *
 * <p>Storage format is identical to the previous direct-push version
 * (latest frame tiles as PNGs), so existing walls load unchanged.</p>
 */
public final class StreamedImageMap extends ImageMap {

    /** Default retained frames per segment when a create info / stored record carries none. */
    static final int DEFAULT_MAX_SEGMENT_FRAMES = 300;

    private final Object frameLock = new Object();
    private final SegmentFrameStore store;
    private final PaletteMapper mapper = new PaletteMapper();
    private BufferedImage[] initialTiles;
    private volatile byte[][] cachedColors;
    private int[][] prevTilePixels;
    // (tile scratch removed: appendTiles reads the strided source directly)

    /** Per-player pointer stamps (set by the owning handle; null = no interactive UI). */
    private volatile PointerTracker pointerTracker;
    /** Precomputed stamp palette indices (construction-time only; see {@link #paletteIndex}). */
    private final byte crosshairIndex;
    private final byte hoverIndex;
    private final byte pressedIndex;
    private final byte disabledIndex;

    private volatile long segmentStartMs;
    private volatile int segmentFps = 12;
    private volatile long segmentGeneration;

    /** Per-player last delivered (generation, seq); WeakHashMap so entries die with the Player object. */
    private final WeakHashMap<Player, long[]> sentState = new WeakHashMap<>();
    private final Object sentLock = new Object();

    public StreamedImageMap(
            final ImageMapManager manager,
            final ImageMapLoader<?, ?> loader,
            final int imageIndex,
            final String name,
            final BufferedImage[] initialTiles,
            final List<MapView> mapViews,
            final List<Integer> mapIds,
            final List<Map<String, MapCursor>> mapMarkers,
            final int width,
            final int height,
            final DitheringType ditheringType,
            final UUID creator,
            final Map<UUID, ImageMapAccessPermissionType> hasAccess,
            final long creationTime,
            final int maxSegmentFrames
    ) {
        super(manager, loader, imageIndex, name, mapViews, mapIds, mapMarkers,
                width, height, ditheringType, creator, hasAccess, creationTime);
        this.store = new SegmentFrameStore(width * height, ImageMapManager::getNextFakeMapId,
                Math.max(16, Math.min(5000, maxSegmentFrames)));
        this.crosshairIndex = paletteIndex(0xFFFFFFFF);
        this.hoverIndex = paletteIndex(0xFFFACC15);
        this.pressedIndex = paletteIndex(0xFFF97316);
        this.disabledIndex = paletteIndex(0xFF64748B);
        this.prevTilePixels = new int[width * height][];
        this.initialTiles = initialTiles;
        this.cacheControlTask.loadCacheIfManual();
    }

    // ---------------------------------------------------------------- producer

    /**
     * Begins a new act segment: clears frames and resets dedup baselines.
     * The caller must fire the resync via {@link #fireUpdatedEvent()} (the
     * display does, on the main thread — sync Bukkit events must never be
     * fired from the producer thread while holding locks).
     */
    public void beginSegment(final int generationFps) {
        synchronized (frameLock) {
            store.reset();
            Arrays.fill(prevTilePixels, null);
            segmentFps = Math.max(1, generationFps);
            segmentStartMs = System.currentTimeMillis();
            segmentGeneration++;
            cachedColors = null;
        }
    }

    /** Fires ImageMapUpdatedEvent on the main thread (scheduling if needed). */
    public void fireUpdatedEvent() {
        Runnable dispatch = () -> Bukkit.getPluginManager().callEvent(new ImageMapUpdatedEvent(this));
        if (Bukkit.isPrimaryThread()) {
            dispatch.run();
            return;
        }
        var crashPlugin = Bukkit.getPluginManager().getPlugin("FrameGUI");
        if (crashPlugin != null) {
            crashPlugin.getServer().getGlobalRegionScheduler().execute(crashPlugin, dispatch);
        } else {
            dispatch.run();
        }
    }

    /**
     * Appends one generated frame: bulk pixel read, per-tile source compare
     * (unchanged tiles skip palette conversion entirely), fast palette
     * mapping for changed tiles, dedup-aware store append.
     *
     * @return number of tiles whose palette content changed.
     */
    public int appendFrame(final BufferedImage combined) {
        synchronized (frameLock) {
            int expectedW = width * MapUtils.MAP_WIDTH;
            int expectedH = height * MapUtils.MAP_WIDTH;
            BufferedImage source = combined;
            if (source.getWidth() != expectedW || source.getHeight() != expectedH) {
                source = MapUtils.resize(combined, width, height);
            }
            SegmentFrameStore.Frame frame;
            if (source.getType() == BufferedImage.TYPE_INT_ARGB
                    && source.getRaster().getDataBuffer() instanceof java.awt.image.DataBufferInt dbi
                    && dbi.getData().length == expectedW * expectedH) {
                // Direct typed-buffer path: no bulk copy, strided tile reads.
                frame = appendTiles(dbi.getData(), expectedW, width, height, mapper, prevTilePixels, store);
            } else {
                int[] px = mapper.scratch(expectedW * expectedH);
                source.getRGB(0, 0, expectedW, expectedH, px, 0, expectedW);
                frame = appendTiles(px, expectedW, width, height, mapper, prevTilePixels, store);
            }
            cachedColors = frame.colors;
            int changed = 0;
            for (boolean c : frame.changedTiles) if (c) changed++;
            return changed;
        }
    }

    /**
     * Tile-append core shared by the direct-buffer and getRGB paths: per-tile
     * early-exit source compare (unchanged tiles skip conversion and reuse the
     * previous palette array), strided palette mapping for changed tiles.
     * Static with injected collaborators so unit tests measure the real path.
     */
    static SegmentFrameStore.Frame appendTiles(final int[] argb, final int stride,
                                               final int tilesX, final int tilesY,
                                               final PaletteMapper mapper,
                                               final int[][] prevTilePixels,
                                               final SegmentFrameStore store) {
        int tiles = tilesX * tilesY;
        SegmentFrameStore.Frame prev = store.frameAt(store.latestSeq());
        byte[][] tileColors = new byte[tiles][];
        for (int i = 0; i < tiles; i++) {
            int ox = (i % tilesX) * 128;
            int oy = (i / tilesX) * 128;
            boolean same = prev != null && prevTilePixels[i] != null;
            if (same) {
                int[] prevPx = prevTilePixels[i];
                outer:
                for (int y = 0; y < 128; y++) {
                    int base = (oy + y) * stride + ox;
                    int pb = y * 128;
                    for (int x = 0; x < 128; x++) {
                        if (argb[base + x] != prevPx[pb + x]) { same = false; break outer; }
                    }
                }
            }
            if (same) {
                tileColors[i] = prev.colors[i];
            } else {
                tileColors[i] = mapper.mapRegion(argb, oy * stride + ox, stride, 128, 128);
                if (prevTilePixels[i] == null) {
                    prevTilePixels[i] = new int[128 * 128];
                }
                for (int y = 0; y < 128; y++) {
                    System.arraycopy(argb, (oy + y) * stride + ox, prevTilePixels[i], y * 128, 128);
                }
            }
        }
        return store.append(tileColors);
    }

    public SegmentFrameStore getStore() {
        return store;
    }

    public long getSegmentGeneration() {
        return segmentGeneration;
    }

    /** Attaches the owning handle's pointer tracker (stamp source for the renderer). */
    void setPointerTracker(final PointerTracker tracker) {
        this.pointerTracker = tracker;
    }

    PointerTracker pointerTracker() {
        return pointerTracker;
    }

    MapView viewAt(final int index) {
        return mapViews.get(index);
    }

    SegmentFrameStore.Frame latestFrame() {
        return store.frameAt(store.latestSeq());
    }

    /**
     * Forced resend of one tile to one player (pointer flush/restore path):
     * renders through {@link StreamedRenderer} for the frame's sequence, so an
     * applicable stamp is applied by the renderer. No-op when offline/unframed.
     */
    void sendTileToPlayer(final Player player, final int tileIndex, final long seq) {
        if (player == null || !player.isOnline() || tileIndex < 0 || tileIndex >= mapViews.size() || seq < 0) {
            return;
        }
        SegmentFrameStore.Frame frame = store.frameAt(seq);
        if (frame == null || tileIndex >= frame.fakeIds.length) {
            return;
        }
        int fakeId = frame.fakeIds[tileIndex];
        if (fakeId < 0) {
            return;
        }
        MapUtils.sendImageMap(fakeId, mapViews.get(tileIndex), (int) frame.seq, List.of(player), null, true);
    }

    /**
     * Maps one opaque ARGB color to its palette index. Uses a throwaway mapper:
     * {@link PaletteMapper} is thread-confined to one producer thread, and the
     * confinement rule stays unconditional by never touching the shared instance here.
     */
    private static byte paletteIndex(final int argb) {
        return new PaletteMapper().mapRegion(new int[]{argb}, 0, 1, 1, 1)[0];
    }

    /**
     * Clones {@code base} and stamps the crosshair + (clipped) element outline.
     * Never mutates the store-owned base array.
     */
    private byte[] applyStamp(final byte[] base, final PointerTracker.StampState stamp, final boolean pressed) {
        byte[] out = base.clone();
        int col = stamp.tileIndex % width;
        int rowTop = stamp.tileIndex / width;
        if (stamp.outlineId != null) {
            byte idx = hoverIndex;
            switch (stamp.outlineState) {
                case HOVER -> idx = pressed ? pressedIndex : hoverIndex;
                case PRESSED -> idx = pressedIndex;
                case DISABLED -> idx = disabledIndex;
                case NORMAL -> idx = hoverIndex;
            }
            int gx0 = Math.max(stamp.outlineX0, col * 128);
            int gx1 = Math.min(stamp.outlineX1, col * 128 + 128);
            int gy0 = Math.max(stamp.outlineY0, rowTop * 128);
            int gy1 = Math.min(stamp.outlineY1, rowTop * 128 + 128);
            for (int gy = gy0; gy < gy1; gy++) {
                int ly = gy - rowTop * 128;
                if (gy < gy0 + 2 || gy >= gy1 - 2) {
                    for (int gx = gx0; gx < gx1; gx++) {
                        out[ly * 128 + (gx - col * 128)] = idx;
                    }
                } else {
                    for (int gx = gx0; gx < Math.min(gx0 + 2, gx1); gx++) {
                        out[ly * 128 + (gx - col * 128)] = idx;
                    }
                    for (int gx = Math.max(gx1 - 2, gx0); gx < gx1; gx++) {
                        out[ly * 128 + (gx - col * 128)] = idx;
                    }
                }
            }
        }
        int cx = Math.max(0, Math.min(127, stamp.px - col * 128));
        int cy = Math.max(0, Math.min(127, stamp.pyTop - rowTop * 128));
        for (int d = -4; d <= 4; d++) {
            int x = cx + d;
            if (x >= 0 && x < 128) out[cy * 128 + x] = crosshairIndex;
            int y = cy + d;
            if (y >= 0 && y < 128) out[y * 128 + cx] = crosshairIndex;
        }
        return out;
    }

    // ---------------------------------------------------------------- animation service

    @Override
    public boolean requiresAnimationService() {
        return true;
    }

    @Override
    public boolean isAnimationPaused() {
        return false;
    }

    @Override
    public void setAnimationPause(final boolean pause) {
        // Live wall: playback is producer-driven; pause is a no-op rather
        // than the base class's UnsupportedOperationException.
    }

    @Override
    public void setCurrentPositionInSequence(final int position) {
        segmentStartMs = System.currentTimeMillis() - (position * 1000L / Math.max(1, segmentFps));
    }

    @Override
    public int getSequenceLength() {
        return Math.max(1, store.size());
    }

    @Override
    public int getCurrentPositionInSequenceWithOffset() {
        if (store.isEmpty()) {
            return 0;
        }
        long elapsed = System.currentTimeMillis() - segmentStartMs;
        long pos = elapsed * segmentFps / 1000;
        if (pos < 0) pos = 0;
        if (pos > Integer.MAX_VALUE) pos = Integer.MAX_VALUE;
        return (int) pos;
    }

    @Override
    public byte[] getRawAnimationColors(final int currentTick, final int index) {
        SegmentFrameStore.Frame frame = store.frameAt(currentTick);
        return frame == null ? null : frame.colors[index];
    }

    @Override
    public int getAnimationFakeMapId(final int currentTick, final int index, final boolean lookbehind) {
        SegmentFrameStore.Frame frame = store.frameAt(currentTick);
        if (frame == null) {
            return -1;
        }
        int id = frame.fakeIds[index];
        if (id >= 0 || !lookbehind) {
            return id;
        }
        for (long s = frame.seq - 1; s >= store.earliestSeq(); s--) {
            SegmentFrameStore.Frame pf = store.frameAt(s);
            if (pf == null) break;
            if (pf.fakeIds[index] >= 0) return pf.fakeIds[index];
        }
        return -1;
    }

    @Override
    public Set<Integer> getFakeMapIds() {
        return store.fakeIdsSnapshot();
    }

    /**
     * Delivers each fake map once per player: only frames/tiles whose fake
     * id differs from the previously delivered frame for that player are
     * sent — immediately (now=true), NOT via the rate-limited queue. The
     * manager sends fake-item swaps right after this call, so queued data
     * could arrive after the swap and tear (a tile visibly lagging one
     * frame behind its neighbours, worst at act transitions). Immediate
     * sends keep data-before-swap ordering on the connection; the
     * per-player dedup here already bounds volume to distinct tiles.
     * Per-player state is keyed by Player identity (WeakHashMap) and
     * reset per segment.
     */
    @Override
    public void sendAnimationFakeMaps(final Collection<? extends Player> players, final MapPacketSentCallback completionCallback) {
        long generation = segmentGeneration;
        long latest = store.latestSeq();
        if (latest < 0) {
            return;
        }
        synchronized (sentLock) {
            sentState.keySet().removeIf(p -> !p.isOnline());
            for (Player player : players) {
                if (!player.isOnline()) {
                    sentState.remove(player);
                    continue;
                }
                long[] state = sentState.get(player);
                long from = (state != null && state[0] == generation) ? state[1] + 1 : store.earliestSeq();
                if (from < store.earliestSeq()) {
                    from = store.earliestSeq();
                }
                SegmentFrameStore.Frame prevFrame = from > 0 ? store.frameAt(from - 1) : null;
                for (long seq = from; seq <= latest; seq++) {
                    SegmentFrameStore.Frame frame = store.frameAt(seq);
                    if (frame == null) continue;
                    for (int i = 0; i < frame.fakeIds.length; i++) {
                        if (seq == from || prevFrame == null || frame.fakeIds[i] != prevFrame.fakeIds[i]) {
                            MapUtils.sendImageMap(frame.fakeIds[i], mapViews.get(i), (int) seq,
                                    Collections.singletonList(player), completionCallback, true);
                        }
                    }
                    prevFrame = frame;
                }
                sentState.put(player, new long[]{generation, latest});
            }
        }
    }

    // ---------------------------------------------------------------- ImageMap contract

    @Override
    public void loadColorCache() {
        SegmentFrameStore s = store;
        if (s == null) {
            return; // during super() construction
        }
        if (Bukkit.isPrimaryThread()) {
            return; // never palette-convert on the main thread (watchdog deadlock, smoke-proven)
        }
        synchronized (frameLock) {
            if (!s.isEmpty()) {
                cachedColors = s.frameAt(s.latestSeq()).colors;
                return;
            }
            if (initialTiles == null || initialTiles.length == 0 || initialTiles[0] == null) {
                return;
            }
            PaletteMapper local = new PaletteMapper();
            byte[][] colors = new byte[initialTiles.length][];
            for (int i = 0; i < initialTiles.length; i++) {
                if (initialTiles[i] != null) {
                    int[] px = new int[128 * 128];
                    initialTiles[i].getRGB(0, 0, 128, 128, px, 0, 128);
                    colors[i] = local.mapRegion(px, 0, 128, 128, 128);
                }
            }
            cachedColors = colors;
        }
    }

    @Override
    public boolean hasColorCached() {
        return cachedColors != null || (store != null && !store.isEmpty());
    }

    @Override
    public void unloadColorCache() {
        cachedColors = null; // segment store is retained (it is the live cache)
    }

    @Override
    public BufferedImage getOriginalImage(final int mapId) {
        int index = mapIds.indexOf(mapId);
        if (index < 0) {
            return null;
        }
        SegmentFrameStore.Frame latest = store == null ? null : store.frameAt(store.latestSeq());
        if (latest != null && latest.colors[index] != null) {
            return paletteToImage(latest.colors[index]);
        }
        return initialTiles != null && index < initialTiles.length ? initialTiles[index] : null;
    }

    @Override
    public ImageMap deepClone(final String name, final UUID creator) throws Exception {
        BufferedImage[] images = latestTileImages();
        StreamedImageMap copy = ((StreamedImageMapLoader) loader).create(
                new StreamedImageMapCreateInfo(manager, name, images, null, width, height, ditheringType, creator,
                        store.maxFrames())).get();
        int i = 0;
        for (Map<String, MapCursor> map : getMapMarkers()) {
            Map<String, MapCursor> newMap = copy.getMapMarkers().get(i++);
            for (Map.Entry<String, MapCursor> entry : map.entrySet()) {
                MapCursor cursor = entry.getValue();
                newMap.put(entry.getKey(), new MapCursor(cursor.getX(), cursor.getY(), cursor.getDirection(),
                        cursor.getType(), cursor.isVisible(), cursor.getCaption()));
            }
        }
        return copy;
    }

    @Override
    public void update(final boolean save) throws Exception {
        reloadColorCache();
        fireUpdatedEvent();
        if (save) {
            save();
        }
    }

    @Override
    public void save(final ImageFrameStorage storage, final boolean saveAsCopy) throws Exception {
        if (imageIndex < 0) {
            throw new IllegalStateException("ImageMap with index < 0 cannot be saved");
        }
        BufferedImage[] tilesCopy = latestTileImages();
        JsonObject json = new JsonObject();
        json.addProperty("type", loader.getIdentifier().asString());
        json.addProperty("index", imageIndex);
        json.addProperty("name", name);
        json.addProperty("width", width);
        json.addProperty("height", height);
        json.addProperty("maxSegmentFrames", store.maxFrames());
        if (ditheringType != null) {
            json.addProperty("ditheringType", ditheringType.getName());
        }
        json.addProperty("creator", creator.toString());
        JsonObject accessJson = new JsonObject();
        for (Map.Entry<UUID, ImageMapAccessPermissionType> entry : accessControl.getPermissions().entrySet()) {
            accessJson.addProperty(entry.getKey().toString(), entry.getValue().name());
        }
        json.add("hasAccess", accessJson);
        json.addProperty("creationTime", creationTime);
        JsonArray mapDataJson = new JsonArray();
        List<String> writtenFiles = new ArrayList<>();
        for (int i = 0; i < mapViews.size(); i++) {
            JsonObject dataJson = new JsonObject();
            dataJson.addProperty("mapid", mapIds.get(i));
            dataJson.addProperty("image", i + ".png");
            JsonArray markerArray = new JsonArray();
            for (Map.Entry<String, MapCursor> entry : mapMarkers.get(i).entrySet()) {
                MapCursor marker = entry.getValue();
                JsonObject markerData = new JsonObject();
                markerData.addProperty("name", entry.getKey());
                markerData.addProperty("x", marker.getX());
                markerData.addProperty("y", marker.getY());
                markerData.addProperty("type", marker.getType().name());
                markerData.addProperty("direction", marker.getDirection());
                markerData.addProperty("visible", marker.isVisible());
                markerData.addProperty("caption", marker.getCaption());
                markerArray.add(markerData);
            }
            dataJson.add("markers", markerArray);
            mapDataJson.add(dataJson);
            writtenFiles.add(i + ".png");
        }
        json.add("mapdata", mapDataJson);
        for (int i = 0; i < tilesCopy.length; i++) {
            if (tilesCopy[i] == null) continue;
            LazyMappedBufferedImage img = StandardLazyMappedBufferedImage.fromImage(tilesCopy[i]);
            var source = storage.getSource(imageIndex, i + ".png");
            if (saveAsCopy) {
                img.saveCopy(source);
            } else if (img.canSetSource(source)) {
                img.setSource(source);
            }
        }
        storage.saveImageMapData(imageIndex, json);
    }

    // ---------------------------------------------------------------- helpers

    private BufferedImage[] latestTileImages() {
        SegmentFrameStore.Frame latest = store == null ? null : store.frameAt(store.latestSeq());
        if (latest == null) {
            return initialTiles == null ? new BufferedImage[0] : Arrays.copyOf(initialTiles, initialTiles.length);
        }
        BufferedImage[] tiles = new BufferedImage[latest.colors.length];
        for (int i = 0; i < tiles.length; i++) {
            tiles[i] = latest.colors[i] != null ? paletteToImage(latest.colors[i]) : null;
        }
        return tiles;
    }

    private static BufferedImage paletteToImage(final byte[] colors) {
        BufferedImage image = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
        int[] px = new int[128 * 128];
        for (int i = 0; i < px.length; i++) {
            px[i] = org.bukkit.map.MapPalette.getColor(colors[i]).getRGB();
        }
        image.setRGB(0, 0, 128, 128, px, 0, 128);
        return image;
    }

    /**
     * Renderer fallback: cached colors only. Never converts palette indices
     * on the calling thread — the vanilla held-map render path runs on the
     * main thread, and conversion there caused the smoke-test deadlock.
     */
    private byte[] fallbackColors(final int index) {
        byte[][] cached = cachedColors;
        if (cached != null && index < cached.length && cached[index] != null) {
            return cached[index];
        }
        return null;
    }

    public static final class StreamedRenderer extends ImageMapRenderer {

        private final StreamedImageMap parent;

        public StreamedRenderer(final StreamedImageMap parent, final int index) {
            super(parent.getManager(), parent, index);
            this.parent = parent;
        }

        /** Fake-map delivery path: MapUtils passes the sequence position as currentTick. */
        @Override
        public MutablePair<byte[], Collection<MapCursor>> renderMap(final MapView mapView, final int currentTick, final Player player) {
            SegmentFrameStore.Frame frame = parent.store.frameAt(currentTick);
            byte[] colors = frame != null ? frame.colors[index] : parent.fallbackColors(index);
            // Per-player stamp hook — this 3-arg fake-map path ONLY (never the
            // vanilla 2-arg render below), and never on the primary thread.
            // The stamped tile is a fresh clone; store arrays are never mutated.
            PointerTracker tracker = parent.pointerTracker;
            if (tracker != null && player != null && colors != null && !Bukkit.isPrimaryThread()) {
                PointerTracker.StampState stamp = tracker.stampFor(player.getUniqueId(), index,
                        parent.getSegmentGeneration());
                if (stamp != null) {
                    long t0 = System.nanoTime();
                    String pressed = tracker.pressedIdFor(player.getUniqueId());
                    byte[] stamped = parent.applyStamp(colors, stamp,
                            stamp.outlineId != null && stamp.outlineId.equals(pressed));
                    tracker.recordStampClone((System.nanoTime() - t0) / 1_000_000.0);
                    colors = stamped;
                }
            }
            Collection<MapCursor> cursors = parent.getMapMarkers().get(index).values();
            return new MutablePair<>(colors, cursors);
        }

        /** Direct (hand-held/vanilla) path: latest frame. */
        @Override
        public MutablePair<byte[], Collection<MapCursor>> renderMap(final MapView mapView, final Player player) {
            SegmentFrameStore.Frame frame = parent.store.frameAt(parent.store.latestSeq());
            byte[] colors = frame != null ? frame.colors[index] : parent.fallbackColors(index);
            Collection<MapCursor> cursors = parent.getMapMarkers().get(index).values();
            return new MutablePair<>(colors, cursors);
        }
    }
}
