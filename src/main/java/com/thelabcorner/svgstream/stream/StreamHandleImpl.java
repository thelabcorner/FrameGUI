package com.thelabcorner.svgstream.stream;

import com.loohp.imageframe.ImageFrame;
import com.loohp.imageframe.objectholders.DitheringType;
import com.loohp.imageframe.objectholders.ImageMap;
import com.loohp.imageframe.objectholders.ImageMapManager;
import com.thelabcorner.svgstream.SvgStreamPlugin;
import com.thelabcorner.svgstream.api.FrameSource;
import com.thelabcorner.svgstream.api.StreamConfig;
import com.thelabcorner.svgstream.api.StreamHandle;
import com.thelabcorner.svgstream.api.StreamClick;
import com.thelabcorner.svgstream.api.StreamDisplay;
import com.thelabcorner.svgstream.api.StreamStats;
import com.thelabcorner.svgstream.api.UiButton;
import com.thelabcorner.svgstream.api.UiPointerEvent;
import com.thelabcorner.svgstream.api.UiStats;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Rotation;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Producer implementation: one daemon thread per handle generating frames
 * at the paced rate, appending them to the animated segment store. All
 * rendering/conversion/packet work happens here or in ImageFrame's own
 * async managers — never on the main thread (map creation futures and
 * inventory delivery are the only main-thread touches, via schedulers).
 */
public final class StreamHandleImpl implements StreamHandle {

    private final SvgStreamPlugin plugin;
    private final StreamConfig config;
    private final FramePacer pacer;
    private final AtomicReference<FrameSource> source = new AtomicReference<>();
    private final AtomicReference<BufferedImage> latestPushed = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile ExecutorService producer;
    private volatile StreamedImageMap map;
    private volatile CompletableFuture<Void> setupFuture;
    private volatile String segmentId;
    private volatile int segmentFps;
    private volatile double lastAppendMs = -1;
    private final Path wallFile;

    private int storedIndex = -1;
    private List<Integer> storedMapIds = List.of();
    private int storedWidth;
    private int storedHeight;

    private volatile StreamDisplay display;
    private final Set<UUID> placedFrameIds = new HashSet<>();
    private volatile Consumer<StreamClick> clickHandler;
    private volatile List<UiButton> uiButtons = List.of();
    private volatile Set<String> buttonIndex = Set.of();
    private final Set<String> disabledButtons = ConcurrentHashMap.newKeySet();
    private volatile Consumer<UiPointerEvent> uiHandler;
    private volatile Consumer<UiPointerEvent> uiClickHandler;
    private final ConcurrentHashMap<UUID, Boolean> crosshairOverrides = new ConcurrentHashMap<>();
    private volatile WallPlane wallPlane;
    private final PointerTracker pointerTracker;
    private volatile long lastPointerErrorMs;
    static final String FRAME_TAG = "svgstream:display";

    StreamHandleImpl(final SvgStreamPlugin plugin, final StreamConfig config) {
        this.plugin = plugin;
        this.config = config;
        this.pacer = new FramePacer(config.generationFps());
        this.segmentFps = config.generationFps();
        String safe = config.name().replaceAll("[^A-Za-z0-9._-]", "_");
        this.wallFile = plugin.getDataFolder().toPath().resolve(safe + ".properties");
        this.pointerTracker = new PointerTracker(
                config.name(),
                config.maxInteractDistance(),
                config.clickDebounceMs(),
                () -> wallPlane,
                () -> uiButtons,
                id -> isButtonEnabled(id),
                player -> isCrosshairEnabled(player),
                (senderPlayer, tileIndex) -> sendTileViaMap(senderPlayer, tileIndex),
                System::currentTimeMillis,
                () -> { StreamedImageMap m = map; return m == null ? -1L : m.getSegmentGeneration(); },
                () -> uiHandler,
                () -> uiClickHandler);
        loadStoredWall();
    }

    // ---------------------------------------------------------------- source/feed

    @Override
    public void setSource(final FrameSource frameSource) {
        source.set(frameSource);
    }

    @Override
    public void pushFrame(final BufferedImage frame) {
        if (frame != null) {
            latestPushed.set(frame);
        }
    }

    @Override
    public void beginSegment(final String newSegmentId, final int generationFps) {
        int fps = Math.max(1, Math.min(20, generationFps));
        synchronized (this) {
            if (newSegmentId != null && newSegmentId.equals(segmentId) && map != null) {
                segmentFps = fps;
                pacer.setTargetFps(fps);
                return;
            }
            segmentId = newSegmentId;
            segmentFps = fps;
            pacer.setTargetFps(fps);
            StreamedImageMap m = map;
            if (m != null) {
                m.beginSegment(fps);
                m.fireUpdatedEvent();
            }
        }
    }

    @Override
    public void setTargetFps(final int generationFps) {
        int fps = Math.max(1, Math.min(20, generationFps));
        segmentFps = fps;
        pacer.setTargetFps(fps);
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public synchronized void start() {
        if (running.get()) {
            return;
        }
        producer = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "SvgStream-" + config.name());
            t.setDaemon(true);
            return t;
        });
        running.set(true);
        producer.submit(this::produceLoop);
    }

    @Override
    public void pause() {
        pacer.setPaused(true);
    }

    @Override
    public void resume() {
        pacer.setPaused(false);
    }

    @Override
    public void stop() {
        running.set(false);
        ExecutorService exec = producer;
        producer = null;
        if (exec != null) {
            exec.shutdownNow();
            try {
                exec.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        StreamedImageMap m = map;
        if (m != null) {
            m.stop();
        }
    }

    @Override
    public void close() {
        stop();
        PointerTracker tracker = pointerTracker;
        if (tracker != null) {
            tracker.stop();
        }
        try {
            if (plugin != null && plugin.getApi() instanceof SvgStreamApiImpl api) {
                api.unregister(this);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public boolean isPaused() {
        return pacer.isPaused();
    }

    private void produceLoop() {
        while (running.get()) {
            try {
                long now = System.currentTimeMillis();
                if (pacer.tryAcquire(now)) {
                    BufferedImage frame = null;
                    FrameSource src = source.get();
                    if (src != null) {
                        frame = src.render(now);
                    } else {
                        frame = latestPushed.get();
                    }
                    StreamedImageMap m = map;
                    if (frame != null && m != null && m.isValid()) {
                        long t0 = System.nanoTime();
                        m.appendFrame(frame);
                        lastAppendMs = (System.nanoTime() - t0) / 1_000_000.0;
                        pacer.recordAppended(now);
                    }
                }
                try {
                    PointerTracker tracker = pointerTracker;
                    if (tracker != null) {
                        tracker.process(now);
                    }
                } catch (Throwable t) {
                    if (now - lastPointerErrorMs > 5000) {
                        lastPointerErrorMs = now;
                        plugin.getLogger().warning("[" + config.name() + "] pointer tracking error (continuing): " + t.getMessage());
                    }
                }
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                plugin.getLogger().warning("[" + config.name() + "] producer error (continuing): " + t.getMessage());
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    // ---------------------------------------------------------------- wall setup

    @Override
    public CompletableFuture<Void> setupWall() {
        if (map != null && map.isValid()) {
            return CompletableFuture.completedFuture(null);
        }
        if (setupFuture != null && !setupFuture.isDone()) {
            return setupFuture;
        }
        setupFuture = CompletableFuture.runAsync(() -> {
            try {
                createOrResolveWall();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, plugin.getSetupExecutor());
        return setupFuture;
    }

    @Override
    public synchronized void adoptExisting(final int imageIndex, final List<Integer> mapIds) {
        // Explicit adoption (migration) wins over any previously persisted
        // library-local state, which may itself be a stale duplicate.
        if (map != null || imageIndex < 0 || mapIds == null
                || mapIds.size() != config.tilesX() * config.tilesY()) {
            return;
        }
        storedIndex = imageIndex;
        storedMapIds = new ArrayList<>(mapIds);
        storedWidth = config.tilesX();
        storedHeight = config.tilesY();
        persistStoredWall();
    }

    private void createOrResolveWall() throws Exception {
        if (tryResolveStored(false)) {
            refreshRenderers(map);
            return;
        }
        // ImageFrame loads persisted maps asynchronously after enable; if we
        // have a stored index, poll briefly so adoption wins over creating a
        // duplicate map wrapping the same physical views. The map-view
        // fallback is only tried after the poll window (a duplicate map
        // wrapping the same views may load first and must not win).
        if (storedIndex >= 0) {
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && map == null) {
                Thread.sleep(250);
                if (tryResolveStored(false)) {
                    refreshRenderers(map);
                    return;
                }
            }
            if (tryResolveStored(true)) {
                refreshRenderers(map);
                return;
            }
        }
        StreamedImageMapLoader loader = plugin.getLoader();
        if (loader == null) {
            throw new IllegalStateException("StreamedImageMapLoader not registered");
        }
        ImageMapManager manager = ImageFrame.imageMapManager;
        List<Integer> reuseIds = storedMapIds.size() == config.tilesX() * config.tilesY() ? storedMapIds : null;
        StreamedImageMapCreateInfo info = new StreamedImageMapCreateInfo(
                manager, config.name(), null, reuseIds,
                config.tilesX(), config.tilesY(),
                DitheringType.NEAREST_COLOR, ImageMap.CONSOLE_CREATOR, config.maxSegmentFrames());
        StreamedImageMap created = loader.create(info).get(60, TimeUnit.SECONDS);
        if (manager.getFromImageId(created.getImageIndex()) == null) {
            manager.addMap(created);
        }
        storedIndex = created.getImageIndex();
        storedMapIds = new ArrayList<>(created.getMapIds());
        storedWidth = config.tilesX();
        storedHeight = config.tilesY();
        persistStoredWall();
        synchronized (this) {
            map = created;
            created.setPointerTracker(pointerTracker);
            if (segmentId != null) {
                created.beginSegment(segmentFps);
                created.fireUpdatedEvent();
            }
        }
        plugin.getLogger().info("[" + config.name() + "] wall created as ImageFrame map #" + storedIndex
                + " (" + storedWidth + "x" + storedHeight + ").");
    }

    /**
     * Re-installs this map's renderers on its views (main thread). Guards
     * against duplicate maps wrapping the same physical views (migration
     * leftovers): the attached map always owns the view renderers, and
     * tracking is bounded so held maps don't churn position updates.
     */
    private void refreshRenderers(final StreamedImageMap m) {
        if (m == null) {
            return;
        }
        CompletableFuture<Void> done = new CompletableFuture<>();
        plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
            try {
                for (int i = 0; i < m.getMapViews().size(); i++) {
                    org.bukkit.map.MapView view = m.getMapViews().get(i);
                    for (org.bukkit.map.MapRenderer r : new ArrayList<>(view.getRenderers())) {
                        view.removeRenderer(r);
                    }
                    view.addRenderer(new StreamedImageMap.StreamedRenderer(m, i));
                    view.setTrackingPosition(false);
                    view.setUnlimitedTracking(false);
                }
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        try {
            done.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            plugin.getLogger().warning("[" + config.name() + "] renderer refresh failed: " + e.getMessage());
        }
    }

    private boolean tryResolveStored(final boolean allowMapViewFallback) {
        StreamedImageMap current = map;
        if (current != null && current.isValid()
                && current.getWidth() == config.tilesX() && current.getHeight() == config.tilesY()) {
            return true;
        }
        ImageMapManager manager = ImageFrame.imageMapManager;
        if (manager == null) {
            return false;
        }
        ImageMap found = null;
        if (storedIndex >= 0) {
            found = manager.getFromImageId(storedIndex);
        }
        if (allowMapViewFallback && found == null && !storedMapIds.isEmpty()) {
            org.bukkit.map.MapView view = Bukkit.getMap(storedMapIds.get(0));
            if (view != null) {
                found = manager.getFromMapView(view);
            }
        }
        if (found instanceof StreamedImageMap live
                && live.getWidth() == config.tilesX() && live.getHeight() == config.tilesY()) {
            map = live;
            live.setPointerTracker(pointerTracker);
            storedIndex = live.getImageIndex();
            storedMapIds = new ArrayList<>(live.getMapIds());
            storedWidth = live.getWidth();
            storedHeight = live.getHeight();
            return true;
        }
        return false;
    }

    @Override
    public boolean isWallReady() {
        StreamedImageMap m = map;
        return m != null && m.isValid();
    }

    @Override
    public int getImageIndex() {
        StreamedImageMap m = map;
        return m != null ? m.getImageIndex() : storedIndex;
    }

    @Override
    public List<Integer> getMapIds() {
        StreamedImageMap m = map;
        return m != null ? new ArrayList<>(m.getMapIds()) : storedMapIds;
    }

    @Override
    public void giveMaps(final Player player) {
        if (player == null) {
            return;
        }
        setupWall().whenComplete((v, err) -> {
            if (err != null || map == null) {
                return;
            }
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                if (!player.isOnline() || map == null) {
                    return;
                }
                String format = ImageFrame.mapItemFormat != null ? ImageFrame.mapItemFormat : "{ImageID}";
                for (ItemStack mapItem : map.getMaps(format)) {
                    var leftover = player.getInventory().addItem(mapItem);
                    for (ItemStack left : leftover.values()) {
                        player.getWorld().dropItemNaturally(player.getLocation(), left);
                    }
                }
            });
        });
    }

    @Override
    public void fillFrames(final List<ItemFrame> frames, final Rotation rotation) {
        setupWall().whenComplete((v, err) -> {
            if (err != null || map == null) {
                return;
            }
            // Rotation.NONE (0) keeps tiles upright; repeated interacts with
            // items in frame rotate them in 45-degree steps — place once,
            // and never interact with filled frames afterwards.
            map.fillItemFrames(frames, rotation == null ? Rotation.NONE : rotation,
                    (frame, item) -> frame.isValid(), (frame, item) -> { },
                    ImageFrame.mapItemFormat != null ? ImageFrame.mapItemFormat : "{ImageID}",
                    item -> item, null);
        });
    }

    @Override
    public StreamStats stats() {
        StreamedImageMap m = map;
        return new StreamStats(
                config.name(),
                pacer.getTargetFps(),
                pacer.deliveredFps(System.currentTimeMillis()),
                pacer.getGenerated(),
                pacer.getAppended(),
                pacer.getSkippedWakeups(),
                m == null ? 0 : m.getStore().size(),
                m == null ? 0 : m.getSegmentGeneration(),
                lastAppendMs,
                running.get(),
                pacer.isPaused(),
                isWallReady(),
                getImageIndex());
    }

    // ---------------------------------------------------------------- placement (STEMCraft-style)

    @Override
    public CompletableFuture<Void> placeAt(final Location backingBlock, final BlockFace facing) {
        if (backingBlock == null || backingBlock.getWorld() == null) {
            throw new IllegalArgumentException("The backing block must have a world");
        }
        if (facing != BlockFace.NORTH && facing != BlockFace.SOUTH && facing != BlockFace.EAST && facing != BlockFace.WEST) {
            throw new IllegalArgumentException("Stream displays must face north, south, east, or west");
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        setupWall().whenComplete((v, err) -> {
            if (err != null) {
                result.completeExceptionally(err);
                return;
            }
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                try {
                    doPlaceAt(backingBlock, facing);
                    result.complete(null);
                } catch (Throwable t) {
                    result.completeExceptionally(t);
                }
            });
        });
        return result;
    }

    private void doPlaceAt(final Location backingBlock, final BlockFace facing) {
        StreamedImageMap m = map;
        if (m == null) {
            throw new IllegalStateException("wall map not created yet");
        }
        org.bukkit.World world = backingBlock.getWorld();
        Location origin = backingBlock.toBlockLocation();
        origin.getChunk().load();
        int tilesX = config.tilesX(), tilesY = config.tilesY();
        int rightX = facing.getModZ();
        int rightZ = -facing.getModX();
        String displayTag = FRAME_TAG + ":" + safeTag(config.name());
        String format = ImageFrame.mapItemFormat != null ? ImageFrame.mapItemFormat : "{ImageID}";

        List<Location> expectedSpawns = new ArrayList<>();
        for (int r = 0; r < tilesY; r++) {
            for (int c = 0; c < tilesX; c++) {
                Location backing = origin.clone().add(rightX * c, r, rightZ * c);
                Location spawn = backing.clone().add(0.5, 0.5, 0.5).add(facing.getDirection().multiply(0.501));
                expectedSpawns.add(spawn);
            }
        }
        // Remove this display's tagged frames that are not at expected spots (stale duplicates).
        int search = Math.max(tilesX, tilesY) + 2;
        for (Entity nearby : world.getNearbyEntities(origin.clone().add(0.5, tilesY / 2.0, 0.5), search, search, search)) {
            if (nearby instanceof ItemFrame frame && frame.getScoreboardTags().contains(displayTag)) {
                boolean expected = expectedSpawns.stream().anyMatch(s -> s.distanceSquared(frame.getLocation()) < 1.44);
                if (!expected) {
                    frame.remove();
                }
            }
        }

        synchronized (this) {
            placedFrameIds.clear();
            Set<UUID> claimed = new HashSet<>();
            for (int rowFromBottom = 0; rowFromBottom < tilesY; rowFromBottom++) {
                for (int col = 0; col < tilesX; col++) {
                    int tileIndex = StreamDisplay.tileIndex(col, rowFromBottom, tilesX, tilesY);
                    Location backing = origin.clone().add(rightX * col, rowFromBottom, rightZ * col);
                    Location spawn = backing.clone().add(0.5, 0.5, 0.5).add(facing.getDirection().multiply(0.501));
                    ItemFrame frame = nearestItemFrame(world, spawn, claimed);
                    boolean spawned = frame == null;
                    if (frame == null) {
                        frame = world.spawn(spawn, ItemFrame.class, e -> {
                            e.setFacingDirection(facing, true);
                            e.setFixed(config.fixedFrames());
                            e.setPersistent(config.persistentFrames());
                            e.addScoreboardTag(FRAME_TAG);
                            e.addScoreboardTag(displayTag);
                        });
                    } else {
                        if (config.fixedFrames()) {
                            frame.setFixed(true);
                        }
                        if (!frame.getScoreboardTags().contains(displayTag)) {
                            frame.addScoreboardTag(displayTag);
                        }
                        if (!frame.getScoreboardTags().contains(FRAME_TAG)) {
                            frame.addScoreboardTag(FRAME_TAG);
                        }
                    }
                    claimed.add(frame.getUniqueId());
                    int rowFromTop = tilesY - 1 - rowFromBottom;
                    frame.setItem(m.getMap(col, rowFromTop, format), false);
                    // Rotation NONE is load-bearing: repeated interacts rotate
                    // frames in 45-degree steps (the rotated-wall screenshot bug).
                    frame.setRotation(Rotation.NONE);
                    placedFrameIds.add(frame.getUniqueId());
                    if (spawned) {
                        trackSpawnedFrame(frame);
                    }
                    if (tileIndex == -1) {
                        throw new IllegalStateException("unreachable");
                    }
                }
            }
            display = new StreamDisplay(config.name(), origin, facing, tilesX, tilesY);
            recomputeWallPlane();
        }
        persistStoredWall();
    }

    // Cached reflective handles into ImageFrame's animation tracking (see trackSpawnedFrame).
    private static volatile java.lang.reflect.Method HANDLE_ENTITY;
    private static volatile java.lang.reflect.Field ITEM_FRAMES;
    private static volatile boolean TRACKING_HOOK_FAILED;

    /**
     * Registers a just-spawned frame with ImageFrame's AnimatedFakeMapManager.
     * API-spawned frames in already-loaded chunks are missed by the manager's
     * discovery (initial scan/chunk-load/player-place/interact), and a frame
     * indexed before its map item was set is stuck with EMPTY animation data
     * (its contains-key guard blocks re-registration) — so drop any stale
     * entry first, then re-run its handler now that the item is in place.
     * Reflection is confined to this spawn path (lookups cached once).
     */
    private void trackSpawnedFrame(final ItemFrame frame) {
        try {
            Object manager = ImageFrame.animatedFakeMapManager;
            if (manager == null) {
                return;
            }
            if (HANDLE_ENTITY == null) {
                synchronized (StreamHandleImpl.class) {
                    if (HANDLE_ENTITY == null) {
                        java.lang.reflect.Method m = manager.getClass().getDeclaredMethod(
                                "handleEntity", Entity.class);
                        m.setAccessible(true);
                        HANDLE_ENTITY = m;
                        java.lang.reflect.Field f = manager.getClass().getDeclaredField("itemFrames");
                        f.setAccessible(true);
                        ITEM_FRAMES = f;
                    }
                }
            }
            ((java.util.Map<?, ?>) ITEM_FRAMES.get(manager)).remove(frame.getUniqueId());
            HANDLE_ENTITY.invoke(manager, frame);
        } catch (Throwable t) {
            if (!TRACKING_HOOK_FAILED) {
                TRACKING_HOOK_FAILED = true;
                plugin.getLogger().warning("[" + config.name() + "] could not register spawned frame with "
                        + "ImageFrame animation tracking (it will animate after chunk reload/interact): " + t.getMessage());
            }
        }
    }

    /** Live fake map ids for manager known-set seeding (empty when unresolved). */
    java.util.Set<Integer> liveFakeMapIds() {
        StreamedImageMap m = map;
        return m == null ? java.util.Set.of() : m.getFakeMapIds();
    }

    private static volatile java.lang.reflect.Field KNOWN_MAP_IDS;
    private static volatile java.lang.reflect.Field PENDING_KNOWN_MAP_IDS;
    private static volatile boolean SEED_HOOK_FAILED;

    /**
     * Seeds the animation manager's per-player known/pending sets with the
     * given live fake ids. Upstream only seeds these ~1s after join; until
     * then it swaps frames without delivering their data first (tearing).
     * Called from the join listener; reflection confined to this path.
     */
    @SuppressWarnings("unchecked")
    static void seedManagerKnown(final Player player, final java.util.Collection<Integer> fakeIds) {
        try {
            Object manager = ImageFrame.animatedFakeMapManager;
            if (manager == null || player == null) {
                return;
            }
            if (KNOWN_MAP_IDS == null) {
                synchronized (StreamHandleImpl.class) {
                    if (KNOWN_MAP_IDS == null) {
                        java.lang.reflect.Field k = manager.getClass().getDeclaredField("knownMapIds");
                        k.setAccessible(true);
                        KNOWN_MAP_IDS = k;
                        java.lang.reflect.Field p = manager.getClass().getDeclaredField("pendingKnownMapIds");
                        p.setAccessible(true);
                        PENDING_KNOWN_MAP_IDS = p;
                    }
                }
            }
            java.util.Set<Integer> knownSet = java.util.concurrent.ConcurrentHashMap.newKeySet();
            knownSet.addAll(fakeIds);
            ((java.util.Map<Object, Object>) KNOWN_MAP_IDS.get(manager))
                    .put(player, knownSet);
            ((java.util.Map<Object, Object>) PENDING_KNOWN_MAP_IDS.get(manager))
                    .put(player, java.util.concurrent.ConcurrentHashMap.newKeySet());
        } catch (Throwable t) {
            if (!SEED_HOOK_FAILED) {
                SEED_HOOK_FAILED = true;
                org.bukkit.Bukkit.getLogger().warning("[FrameGUI] could not seed manager known-set on join: " + t.getMessage());
            }
        }
    }

    private ItemFrame nearestItemFrame(final org.bukkit.World world, final Location spawn,
                                       final Set<UUID> claimed) {
        ItemFrame best = null;
        double bestDist = Double.MAX_VALUE;
        // Radius must stay below the 1.0 tile spacing: with a wider box a
        // missing frame's slot would steal its neighbour (which later
        // iterations then reclaim), leaving the slot permanently empty.
        for (Entity e : world.getNearbyEntities(spawn, 0.49, 0.49, 0.49)) {
            if (e instanceof ItemFrame frame && !claimed.contains(frame.getUniqueId())) {
                double d = spawn.distanceSquared(frame.getLocation());
                if (d < bestDist) {
                    bestDist = d;
                    best = frame;
                }
            }
        }
        return best;
    }

    @Override
    public Optional<com.thelabcorner.svgstream.api.StreamDisplay> getDisplay() {
        return Optional.ofNullable(display);
    }

    @Override
    public void setClickHandler(final Consumer<com.thelabcorner.svgstream.api.StreamClick> handler) {
        this.clickHandler = handler;
    }

    /** Resolves a clicked map id to this stream's tile, for the click listener. */
    Optional<com.thelabcorner.svgstream.api.StreamClick> resolveClick(final int mapId, final Player player) {
        StreamedImageMap m = map;
        if (m == null) {
            return Optional.empty();
        }
        int tileIndex = m.getMapIds().indexOf(mapId);
        if (tileIndex < 0) {
            return Optional.empty();
        }
        int col = tileIndex % config.tilesX();
        int rowFromBottom = config.tilesY() - 1 - (tileIndex / config.tilesX());
        return Optional.of(new com.thelabcorner.svgstream.api.StreamClick(
                config.name(), player, col, rowFromBottom, tileIndex));
    }

    void deliverClick(final com.thelabcorner.svgstream.api.StreamClick click) {
        Consumer<com.thelabcorner.svgstream.api.StreamClick> handler = clickHandler;
        if (handler != null) {
            handler.accept(click);
        }
    }

    // ---------------------------------------------------------------- interactive UI

    @Override
    public void setUiButtons(final List<UiButton> buttons) {
        List<UiButton> copy = buttons == null ? List.of() : List.copyOf(buttons);
        uiButtons = copy;
        Set<String> ids = new HashSet<>();
        for (UiButton b : copy) {
            ids.add(b.id());
        }
        buttonIndex = ids;
        disabledButtons.retainAll(ids);
        pointerTracker.invalidate();
    }

    @Override
    public List<UiButton> getUiButtons() {
        return uiButtons;
    }

    @Override
    public void setButtonEnabled(final String elementId, final boolean enabled) {
        if (elementId == null) {
            return;
        }
        if (enabled) {
            disabledButtons.remove(elementId);
        } else {
            disabledButtons.add(elementId);
        }
        pointerTracker.invalidate();
    }

    @Override
    public boolean isButtonEnabled(final String elementId) {
        if (elementId == null) {
            return false;
        }
        return buttonIndex.contains(elementId) && !disabledButtons.contains(elementId);
    }

    @Override
    public void setUiHandler(final Consumer<UiPointerEvent> handler) {
        this.uiHandler = handler;
    }

    @Override
    public void setUiClickHandler(final Consumer<UiPointerEvent> handler) {
        this.uiClickHandler = handler;
    }

    @Override
    public void setCrosshairEnabled(final Player player, final Boolean enabled) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        if (id == null) {
            return;
        }
        if (enabled == null) {
            crosshairOverrides.remove(id);
        } else {
            crosshairOverrides.put(id, enabled);
        }
    }

    @Override
    public boolean isCrosshairEnabled(final Player player) {
        if (player == null || !config.interactionEnabled()) {
            return false;
        }
        UUID id = player.getUniqueId();
        if (id == null) {
            return false;
        }
        Boolean override = crosshairOverrides.get(id);
        return override != null ? override : config.crosshairByDefault();
    }

    @Override
    public boolean triggerUiClick(final Player player, final String elementId) {
        if (player == null || elementId == null || !config.interactionEnabled()) {
            return false;
        }
        return pointerTracker.triggerClick(player, elementId);
    }

    @Override
    public UiStats uiStats() {
        return pointerTracker.snapshotStats(config.interactionEnabled());
    }

    StreamConfig streamConfig() {
        return config;
    }

    /** Listener entry point: stamps one aim snapshot (interaction-gated). */
    void captureAim(final Player player, final double ex, final double ey, final double ez,
                    final double dx, final double dy, final double dz, final boolean sneaking) {
        if (player == null || !config.interactionEnabled()) {
            return;
        }
        pointerTracker.capture(player, ex, ey, ez, dx, dy, dz, sneaking);
    }

    /** Listener entry point: drops pointer state for a quitting player on this handle. */
    void clearPointerPlayer(final Player player) {
        if (player != null) {
            pointerTracker.clearPlayer(player);
        }
    }

    /** Listener entry point: synchronous activation from captured eye primitives. */
    boolean tryActivateAt(final Player player, final double ex, final double ey, final double ez,
                          final double dx, final double dy, final double dz, final boolean sneaking) {
        if (player == null || sneaking || !config.interactionEnabled()) {
            return false;
        }
        if (wallPlane == null || uiButtons.isEmpty()) {
            return false;
        }
        return pointerTracker.activateAt(player, ex, ey, ez, dx, dy, dz, sneaking);
    }

    /** Entity-click entry point: activation from the player's current eye snapshot (main thread). */
    boolean tryActivateCurrent(final Player player) {
        if (player == null || player.isSneaking() || !config.interactionEnabled()) {
            return false;
        }
        if (wallPlane == null || uiButtons.isEmpty()) {
            return false;
        }
        org.bukkit.Location eye = player.getEyeLocation();
        org.bukkit.util.Vector dir = eye.getDirection();
        return pointerTracker.activateAt(player, eye.getX(), eye.getY(), eye.getZ(),
                dir.getX(), dir.getY(), dir.getZ(), false);
    }

    private void recomputeWallPlane() {
        StreamDisplay d = display;
        wallPlane = d == null ? null : WallPlane.fromDisplay(d);
        PointerTracker tracker = pointerTracker;
        if (tracker != null) {
            tracker.invalidate();
        }
    }

    /** Pre-delivers the current frame's tiles to a just-joined player (immediate sends). */
    void deliverCurrentFrame(final Player player) {
        StreamedImageMap m = map;
        if (m == null || player == null || !player.isOnline()) {
            return;
        }
        SegmentFrameStore.Frame frame = m.latestFrame();
        if (frame == null) {
            return;
        }
        for (int i = 0; i < frame.fakeIds.length; i++) {
            m.sendTileToPlayer(player, i, frame.seq);
        }
    }

    private void sendTileViaMap(final Player player, final int tileIndex) {
        StreamedImageMap m = map;
        if (m == null || player == null) {
            return;
        }
        SegmentFrameStore.Frame frame = m.latestFrame();
        if (frame == null) {
            return;
        }
        m.sendTileToPlayer(player, tileIndex, frame.seq);
    }

    @Override
    public boolean deleteWall() {
        boolean existed;
        synchronized (this) {
            existed = map != null || storedIndex >= 0;
        }
        Runnable task = () -> {
            StreamedImageMap m = map;
            if (m != null) {
                for (UUID id : new ArrayList<>(placedFrameIds)) {
                    Entity e = Bukkit.getEntity(id);
                    if (e != null) e.remove();
                }
                if (display != null && display.backingBlock().getWorld() != null) {
                    String displayTag = FRAME_TAG + ":" + safeTag(config.name());
                    int search = Math.max(config.tilesX(), config.tilesY()) + 2;
                    for (Entity e : display.backingBlock().getWorld().getNearbyEntities(
                            display.backingBlock().clone().add(0.5, config.tilesY() / 2.0, 0.5), search, search, search)) {
                        if (e instanceof ItemFrame frame && frame.getScoreboardTags().contains(displayTag)) {
                            frame.remove();
                        }
                    }
                }
                try {
                    ImageFrame.imageMapManager.deleteMap(m.getImageIndex());
                } catch (Throwable ignored) {
                }
            }
            synchronized (this) {
                map = null;
                display = null;
                wallPlane = null;
                pointerTracker.invalidate();
                placedFrameIds.clear();
                storedIndex = -1;
                storedMapIds = List.of();
                storedWidth = 0;
                storedHeight = 0;
            }
            try {
                Files.deleteIfExists(wallFile);
            } catch (IOException ignored) {
            }
        };
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, task);
        }
        return existed;
    }

    static String safeTag(final String id) {
        return id.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    // ---------------------------------------------------------------- persistence

    /**
     * One-time migration: pre-rename data lived in plugins/ImageFrameSvgStream/;
     * the plugin rename changed the data folder, orphaning persisted display
     * geometry (wall plane). Copy the legacy properties file over once.
     */
    private boolean needsMigration() {
        if (!Files.exists(wallFile)) {
            return true;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(wallFile)) {
            p.load(in);
            return p.getProperty("backingWorld", "").isBlank();
        } catch (Exception e) {
            return true;
        }
    }

    private void migrateLegacyWallFile() {
        try {
            Path parent = wallFile.getParent();
            if (parent == null || parent.getParent() == null || !needsMigration()) {
                return;
            }
            Path legacy = parent.getParent().resolve("ImageFrameSvgStream").resolve(wallFile.getFileName());
            if (Files.exists(legacy)) {
                Files.createDirectories(parent);
                Files.copy(legacy, wallFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                plugin.getLogger().info("[" + config.name() + "] migrated wall properties from legacy ImageFrameSvgStream data folder.");
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[" + config.name() + "] legacy wall properties migration failed: " + e.getMessage());
        }
    }

    private void loadStoredWall() {
        migrateLegacyWallFile();
        if (!Files.exists(wallFile)) {
            return;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(wallFile)) {
            p.load(in);
            storedIndex = Integer.parseInt(p.getProperty("index", "-1"));
            storedWidth = Integer.parseInt(p.getProperty("width", "0"));
            storedHeight = Integer.parseInt(p.getProperty("height", "0"));
            String ids = p.getProperty("mapIds", "");
            List<Integer> parsed = new ArrayList<>();
            if (!ids.isBlank()) {
                for (String part : ids.split(",")) {
                    parsed.add(Integer.parseInt(part.trim()));
                }
            }
            storedMapIds = parsed;
            String backingWorld = p.getProperty("backingWorld", "");
            if (!backingWorld.isBlank()) {
                try {
                    org.bukkit.World w = Bukkit.getWorld(backingWorld);
                    if (w != null) {
                        Location backing = new Location(w,
                                Double.parseDouble(p.getProperty("backingX", "0")),
                                Double.parseDouble(p.getProperty("backingY", "0")),
                                Double.parseDouble(p.getProperty("backingZ", "0")));
                        display = new com.thelabcorner.svgstream.api.StreamDisplay(
                                config.name(), backing,
                                BlockFace.valueOf(p.getProperty("facing", "SOUTH")),
                                storedWidth > 0 ? storedWidth : config.tilesX(),
                                storedHeight > 0 ? storedHeight : config.tilesY());
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[" + config.name() + "] failed to read wall properties: " + e.getMessage());
        }
        recomputeWallPlane();
    }

    private void persistStoredWall() {
        try {
            if (wallFile.getParent() != null) {
                Files.createDirectories(wallFile.getParent());
            }
            Properties p = new Properties();
            p.setProperty("index", Integer.toString(storedIndex));
            p.setProperty("width", Integer.toString(storedWidth));
            p.setProperty("height", Integer.toString(storedHeight));
            StringBuilder ids = new StringBuilder();
            for (int i = 0; i < storedMapIds.size(); i++) {
                if (i > 0) ids.append(',');
                ids.append(storedMapIds.get(i));
            }
            p.setProperty("mapIds", ids.toString());
            StreamDisplay d = display;
            if (d != null) {
                p.setProperty("backingWorld", d.backingBlock().getWorld() != null ? d.backingBlock().getWorld().getName() : "");
                p.setProperty("backingX", Double.toString(d.backingBlock().getX()));
                p.setProperty("backingY", Double.toString(d.backingBlock().getY()));
                p.setProperty("backingZ", Double.toString(d.backingBlock().getZ()));
                p.setProperty("facing", d.facing().name());
            }
            try (var out = Files.newOutputStream(wallFile)) {
                p.store(out, "svgstream wall (ImageFrame streamed map)");
            }
        } catch (IOException e) {
            plugin.getLogger().warning("[" + config.name() + "] failed to persist wall properties: " + e.getMessage());
        }
    }
}
