package com.thelabcorner.svgstream.stream;

import org.bukkit.map.MapPalette;

/**
 * Fast exact-RGB -> map-palette-index mapper.
 *
 * <p>Bukkit's {@code MapPalette.imageToBytes} (ImageFrame's NEAREST_COLOR)
 * allocates a {@code Color} per pixel and does a 248-entry distance search
 * per distinct color on every frame (~115 ms for 512×384 measured).
 * This mapper keeps an open-addressing cache from exact RGB to palette
 * index: steady-state frames are mostly cache hits (the wall palette is
 * identical frame-to-frame), and misses compute the same squared-
 * Euclidean nearest entry over the same 248-color palette.</p>
 *
 * <p>Thread confinement: one producer thread owns an instance. Fallback
 * callers must use their own throwaway instance (see
 * {@code LiveWallImageMap.loadColorCache}). The cache is insertion-capped:
 * once half full, new colors are computed without caching, so probing
 * always terminates (an unbounded open-addressing table that fills up
 * would spin forever — found by watchdog deadlock in smoke testing).</p>
 */
public final class PaletteMapper {

    private static final int PALETTE_SIZE = 248;
    private static final int[] PALETTE_RGB = new int[PALETTE_SIZE];
    private static final int[] PALETTE_R = new int[PALETTE_SIZE];
    private static final int[] PALETTE_G = new int[PALETTE_SIZE];
    private static final int[] PALETTE_B = new int[PALETTE_SIZE];
    private static final int TABLE_SIZE = 1 << 16; // power of two, load factor kept low

    static {
        for (int i = 0; i < PALETTE_SIZE; i++) {
            java.awt.Color c = MapPalette.getColor((byte) i);
            PALETTE_RGB[i] = (c.getRed() << 16) | (c.getGreen() << 8) | c.getBlue();
            PALETTE_R[i] = c.getRed();
            PALETTE_G[i] = c.getGreen();
            PALETTE_B[i] = c.getBlue();
        }
    }

    private final int[] tableKeys = new int[TABLE_SIZE];
    private final byte[] tableValues = new byte[TABLE_SIZE];
    private final boolean[] tableOccupied = new boolean[TABLE_SIZE];
    private int insertions;
    private int[] scratch = new int[0];

    /** Reusable bulk pixel buffer (grows as needed); producer-thread confined. */
    public int[] scratch(final int pixels) {
        if (scratch.length < pixels) {
            scratch = new int[pixels];
        }
        return scratch;
    }

    /** Maps a rectangular ARGB region to palette indices (new byte[w*h]). Producer-thread confined. */
    public byte[] mapRegion(final int[] argb, final int offset, final int stride, final int w, final int h) {
        byte[] out = new byte[w * h];
        int o = 0;
        int lastArgb = 0;
        byte lastIdx = 0;
        boolean lastSet = false;
        for (int y = 0; y < h; y++) {
            int row = offset + y * stride;
            for (int x = 0; x < w; x++) {
                int v = argb[row + x];
                if (lastSet && v == lastArgb) {
                    out[o++] = lastIdx;
                } else {
                    byte idx = indexFor(v);
                    lastArgb = v;
                    lastIdx = idx;
                    lastSet = true;
                    out[o++] = idx;
                }
            }
        }
        return out;
    }

    private byte indexFor(final int argb) {
        int alpha = (argb >>> 24) & 0xFF;
        if (alpha < 128) {
            return 0; // MapPalette.TRANSPARENT
        }
        int rgb = argb & 0xFFFFFF;
        int slot = hash(rgb) & (TABLE_SIZE - 1);
        for (int probe = 0; probe < TABLE_SIZE; probe++) {
            if (!tableOccupied[slot]) {
                byte idx = nearest(rgb);
                if (insertions < TABLE_SIZE / 2) {
                    tableOccupied[slot] = true;
                    tableKeys[slot] = rgb;
                    tableValues[slot] = idx;
                    insertions++;
                }
                return idx;
            }
            if (tableKeys[slot] == rgb) {
                return tableValues[slot];
            }
            slot = (slot + 1) & (TABLE_SIZE - 1);
        }
        return nearest(rgb); // table saturated: bounded probe above already returned; unreachable
    }

    /**
     * Bukkit MapPalette's exact distance (redmean metric, ×2 integer form):
     * {@code (1024 + r1+r2)·dr² + 2048·dg² + (1534 − (r1+r2))·db²}, searched
     * over palette indices 4..247 (Bukkit skips the transparent entries).
     * Verified bit-identical to MapPalette.imageToBytes in tests.
     */
    private static byte nearest(final int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        int best = 4;
        long bestDist = Long.MAX_VALUE;
        for (int i = 4; i < PALETTE_SIZE; i++) {
            int pr = PALETTE_R[i];
            int dr = r - pr;
            int dg = g - PALETTE_G[i];
            int db = b - PALETTE_B[i];
            long dist = (long) (1024 + r + pr) * dr * dr + 2048L * dg * dg + (long) (1534 - (r + pr)) * db * db;
            if (dist < bestDist) {
                bestDist = dist;
                best = i;
                if (dist == 0) break;
            }
        }
        return (byte) best;
    }

    private static int hash(final int rgb) {
        int h = rgb * 0x9E3779B1;
        return h ^ (h >>> 16);
    }

    /** Palette RGB for an index (save/reconstruction paths). */
    public static int paletteRgb(final int index) {
        return PALETTE_RGB[index & 0xFF];
    }
}
