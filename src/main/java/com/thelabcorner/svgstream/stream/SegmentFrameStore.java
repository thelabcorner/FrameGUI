package com.thelabcorner.svgstream.stream;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;

/**
 * Bounded rolling store of palette-converted wall frames for one act
 * segment. Pure Java (no Bukkit/ImageFrame types) so it is unit-testable.
 *
 * <p>Per-tile dedup: a tile whose palette bytes are identical to the
 * previous frame reuses the previous frame's fake map id and color array
 * (no allocation, no resend). Fake ids are allocated once per distinct
 * tile content via the supplied allocator (production:
 * {@code ImageMapManager::getNextFakeMapId}).</p>
 *
 * <p>Ring eviction: at most {@code maxFrames} frames are retained; the
 * oldest are evicted (their unreferenced fake ids leave the live set).
 * Sequence numbers are monotonic within a segment and never reused, so
 * playback indices remain stable as the ring advances.</p>
 */
public final class SegmentFrameStore {

    public static final class Frame {
        public final long seq;
        public final int[] fakeIds;
        public final byte[][] colors;
        public final boolean[] changedTiles;

        Frame(final long seq, final int[] fakeIds, final byte[][] colors, final boolean[] changedTiles) {
            this.seq = seq;
            this.fakeIds = fakeIds;
            this.colors = colors;
            this.changedTiles = changedTiles;
        }
    }

    private final int tileCount;
    private final IntSupplier fakeIdAllocator;
    private final int maxFrames;
    private final List<Frame> frames = new ArrayList<>(); // index 0 = earliest retained (O(1) frameAt)
    private final Map<Integer, Integer> fakeIdRefCounts = new HashMap<>();
    private Set<Integer> fakeIdsCache;
    private byte[][] lastColors;
    private int[] lastFakeIds;
    private long nextSeq;

    public SegmentFrameStore(final int tileCount, final IntSupplier fakeIdAllocator, final int maxFrames) {
        if (tileCount <= 0) throw new IllegalArgumentException("tileCount must be > 0");
        if (maxFrames <= 0) throw new IllegalArgumentException("maxFrames must be > 0");
        this.tileCount = tileCount;
        this.fakeIdAllocator = fakeIdAllocator;
        this.maxFrames = maxFrames;
    }

    public synchronized void reset() {
        frames.clear();
        fakeIdRefCounts.clear();
        lastColors = null;
        lastFakeIds = null;
        nextSeq = 0;
        fakeIdsCache = null;
    }

    /**
     * Appends one frame of per-tile palette bytes. Unchanged tiles reuse
     * the previous frame's fake id and color array reference.
     */
    public synchronized Frame append(final byte[][] tileColors) {
        if (tileColors.length != tileCount) {
            throw new IllegalArgumentException("expected " + tileCount + " tiles, got " + tileColors.length);
        }
        int[] fakeIds = new int[tileCount];
        byte[][] colors = new byte[tileCount][];
        boolean[] changed = new boolean[tileCount];
        for (int i = 0; i < tileCount; i++) {
            if (lastColors != null && (lastColors[i] == tileColors[i] || Arrays.equals(lastColors[i], tileColors[i]))) {
                fakeIds[i] = lastFakeIds[i];
                colors[i] = lastColors[i];
                fakeIdRefCounts.merge(fakeIds[i], 1, Integer::sum);
            } else {
                fakeIds[i] = fakeIdAllocator.getAsInt();
                fakeIdsCache = null;
                colors[i] = tileColors[i];
                fakeIdRefCounts.merge(fakeIds[i], 1, Integer::sum);
                changed[i] = true;
            }
        }
        Frame frame = new Frame(nextSeq++, fakeIds, colors, changed);
        frames.add(frame);
        lastColors = colors;
        lastFakeIds = fakeIds;
        while (frames.size() > maxFrames) {
            Frame evicted = frames.remove(0);
            for (int id : evicted.fakeIds) {
                int refs = fakeIdRefCounts.merge(id, -1, Integer::sum);
                if (refs <= 0) {
                    fakeIdRefCounts.remove(id);
                }
            }
        }
        return frame;
    }

    /** Frame at a sequence position, clamped to the retained range. Null when empty. */
    public synchronized Frame frameAt(final long seq) {
        if (frames.isEmpty()) {
            return null;
        }
        Frame first = frames.get(0);
        Frame last = frames.get(frames.size() - 1);
        if (seq <= first.seq) return first;
        if (seq >= last.seq) return last;
        int idx = (int) (seq - first.seq);
        return idx >= 0 && idx < frames.size() ? frames.get(idx) : last;
    }

    public synchronized long latestSeq() {
        return frames.isEmpty() ? -1 : frames.get(frames.size() - 1).seq;
    }

    public synchronized long earliestSeq() {
        return frames.isEmpty() ? 0 : frames.get(0).seq;
    }

    public synchronized int size() {
        return frames.size();
    }

    public synchronized boolean isEmpty() {
        return frames.isEmpty();
    }

    /** Retention bound this store was created with. */
    public synchronized int maxFrames() {
        return maxFrames;
    }

    /** Live fake ids in the retained window (cached unmodifiable snapshot). */
    public synchronized Set<Integer> fakeIdsSnapshot() {
        if (fakeIdsCache == null) {
            fakeIdsCache = Collections.unmodifiableSet(new HashSet<>(fakeIdRefCounts.keySet()));
        }
        return fakeIdsCache;
    }
}
