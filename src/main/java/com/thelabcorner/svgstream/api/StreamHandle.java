package com.thelabcorner.svgstream.api;

import org.bukkit.Location;
import org.bukkit.Rotation;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * One live stream onto an ImageFrame animated map.
 *
 * <p>Lifecycle: {@link #setSource} / {@link #pushFrame} feed frames →
 * {@link #start()} begins the producer thread → {@link #beginSegment}
 * at content discontinuities (viewers resync; playback position resets)
 * → {@link #pause()}/{@link #resume()}/{@link #stop()} control production.
 * Playback itself is always driven by ImageFrame's
 * {@code AnimatedFakeMapManager} swapping fake map ids at tick rate.</p>
 */
public interface StreamHandle extends AutoCloseable {

    /** Pull-model source used by the producer thread when running. */
    void setSource(FrameSource source);

    /** Push-model convenience: stores the newest frame for the producer to append at pace. */
    void pushFrame(BufferedImage frame);

    /**
     * Begins a new segment at the given generation fps: clears the frame
     * store, resets playback position, and resyncs viewers via
     * ImageMapUpdatedEvent. No-op when the segment id is unchanged.
     */
    void beginSegment(String segmentId, int generationFps);

    void setTargetFps(int generationFps);

    void start();

    void pause();

    void resume();

    void stop();

    boolean isRunning();

    boolean isPaused();

    /** Creates the underlying ImageFrame map if needed (async-safe to call repeatedly). */
    CompletableFuture<Void> setupWall();

    /**
     * Adopts an already-existing ImageFrame map (by storage index + map ids)
     * as this stream's backing map, e.g. when migrating a wall created by a
     * previous implementation. No-op if a wall is already resolved/created.
     */
    void adoptExisting(int imageIndex, List<Integer> mapIds);

    /**
     * Places (or repairs) this display's item frames on the backing wall:
     * existing frames at the expected positions are reused and normalized
     * (correct map, rotation 0, fixed per config); missing frames are
     * spawned facing {@code facing}, tagged, and filled. The backing block
     * is the display's bottom-left block as seen from the front.
     */
    CompletableFuture<Void> placeAt(Location backingBlock, BlockFace facing);

    /** The placed display definition, if {@link #placeAt} has run (persisted across restarts). */
    Optional<StreamDisplay> getDisplay();

    /** Registers/replaces the tile click callback (managed frames are click-protected from rotation). */
    void setClickHandler(Consumer<StreamClick> handler);

    /** Removes placed frames and the underlying ImageFrame map. */
    boolean deleteWall();

    boolean isWallReady();

    int getImageIndex();

    List<Integer> getMapIds();

    /** Delivers filled maps for this wall to a player (scheduled on the main thread internally). */
    void giveMaps(Player player);

    /** Places this wall's maps into the given item frames at the given rotation (main thread internally). */
    void fillFrames(List<ItemFrame> frames, Rotation rotation);

    StreamStats stats();

    @Override
    void close();
}
