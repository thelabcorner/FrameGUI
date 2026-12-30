package com.thelabcorner.svgstream.stream;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SegmentFrameStoreTest {

    private static byte[] tile(final int v) {
        byte[] b = new byte[16];
        java.util.Arrays.fill(b, (byte) v);
        return b;
    }

    @Test
    void dedupReusesFakeIdsAndColorRefsForUnchangedTiles() {
        AtomicInteger nextId = new AtomicInteger(1000);
        SegmentFrameStore store = new SegmentFrameStore(3, nextId::getAndIncrement, 100);
        SegmentFrameStore.Frame f0 = store.append(new byte[][]{tile(1), tile(2), tile(3)});
        SegmentFrameStore.Frame f1 = store.append(new byte[][]{tile(1), tile(9), tile(3)}); // fresh arrays, equal content for tiles 0,2
        assertEquals(f0.fakeIds[0], f1.fakeIds[0]);
        assertEquals(f0.fakeIds[2], f1.fakeIds[2]);
        assertTrue(f1.fakeIds[1] != f0.fakeIds[1]);
        assertSame(f0.colors[0], f1.colors[0], "unchanged tile must reuse the previous color array");
        assertTrue(f1.changedTiles[1]);
        assertFalse(f1.changedTiles[0]);
        assertEquals(1004, nextId.get(), "exactly one new fake id allocated for the changed tile");
        assertEquals(4, store.fakeIdsSnapshot().size(), "1000,1002 retained from frame0 plus 1001,1003");
    }

    @Test
    void ringEvictionAndClamping() {
        AtomicInteger nextId = new AtomicInteger(0);
        SegmentFrameStore store = new SegmentFrameStore(1, nextId::getAndIncrement, 3);
        for (int i = 0; i < 5; i++) {
            store.append(new byte[][]{tile(i + 1)});
        }
        assertEquals(3, store.size());
        assertEquals(2, store.earliestSeq());
        assertEquals(4, store.latestSeq());
        assertEquals(2, store.frameAt(0).seq, "below-range seq clamps to earliest retained");
        assertEquals(4, store.frameAt(999).seq, "above-range seq clamps to latest (freeze-on-last)");
        assertEquals(3, store.fakeIdsSnapshot().size() <= 3 ? 3 : -1);
        store.reset();
        assertTrue(store.isEmpty());
        assertEquals(-1, store.latestSeq());
        assertEquals(0, store.frameAt(0) == null ? 0 : 1);
    }

    @Test
    void fakeIdsStayLiveWhileReferencedByRetainedFrames() {
        AtomicInteger nextId = new AtomicInteger(5000);
        SegmentFrameStore store = new SegmentFrameStore(2, nextId::getAndIncrement, 2);
        SegmentFrameStore.Frame f0 = store.append(new byte[][]{tile(1), tile(2)});
        store.append(new byte[][]{tile(1), tile(3)}); // tile0 unchanged (shared id), tile1 new
        // Evict f0 by appending a third frame; tile0 id shared with f1 must stay live.
        store.append(new byte[][]{tile(1), tile(4)});
        assertTrue(store.fakeIdsSnapshot().contains(f0.fakeIds[0]), "shared tile0 fake id must remain live");
        assertFalse(store.fakeIdsSnapshot().contains(f0.fakeIds[1]), "evicted unique fake id must leave the live set");
    }
}
