package com.thelabcorner.svgstream.stream;

import com.thelabcorner.svgstream.svg.SvgScene;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end producer pipeline cost (the production append path replicated
 * at the unit level): SVG static render -> bulk pixel read -> per-tile
 * source compare (unchanged tiles skip conversion) -> PaletteMapper ->
 * SegmentFrameStore append. Budgets guard the generation-fps defaults.
 * Baselines before extraction (in-Crash, Bukkit palette conversion):
 * ~118 ms/frame at 512x384.
 */
class PipelinePerfTest {

    private static final String SVG = """
        <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 384" width="512" height="384">
          <defs>
            <linearGradient id="sky" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0" stop-color="#070B1E"/>
              <stop offset="0.7" stop-color="#2A3F6E"/>
              <stop offset="1" stop-color="#3A2B5E"/>
            </linearGradient>
          </defs>
          <rect width="512" height="384" fill="url(#sky)"/>
          <path d="M0 330 L70 268 L132 312 L205 252 L278 318 L350 266 L425 314 L512 272 L512 384 L0 384 Z" fill="#0A1122"/>
          <circle cx="460" cy="60" r="14" fill="#E8ECF5"/>
          <text x="30" y="60" font-family="SansSerif" font-size="28" font-weight="bold" fill="#FFFFFF">2.50x</text>
        </svg>
        """;

    @Test
    void appendPipelinePerfBudget() throws Exception {
        for (int[] size : new int[][]{{512, 384}, {768, 576}}) {
            int w = size[0], h = size[1];
            int tilesX = w / 128, tiles = tilesX * (h / 128);
            try (SvgScene scene = SvgScene.parse(SVG)) {
                scene.renderStatic(w, h); // warm + cache
            }
            SvgScene scene = SvgScene.parse(SVG);
            PaletteMapper mapper = new PaletteMapper();
            AtomicInteger ids = new AtomicInteger(1_000_000);
            SegmentFrameStore store = new SegmentFrameStore(tiles, ids::getAndIncrement, 300);
            int[][] prevTilePixels = new int[tiles][];

            // Palette agreement vs Bukkit on the first frame.
            BufferedImage first = scene.renderStatic(w, h);
            byte[] viaBukkit = com.loohp.imageframe.utils.MapUtils.toMapPaletteBytes(
                    first, com.loohp.imageframe.objectholders.DitheringType.NEAREST_COLOR);
            int[] px0 = mapper.scratch(w * h);
            first.getRGB(0, 0, w, h, px0, 0, w);
            byte[] viaMapper = mapper.mapRegion(px0, 0, w, w, h);
            int agree = 0;
            for (int i = 0; i < viaBukkit.length; i++) if (viaBukkit[i] == viaMapper[i]) agree++;
            double agreement = agree / (double) viaBukkit.length;
            System.out.printf("PERF palette agreement %dx%d: %.3f%n", w, h, agreement);
            assertTrue(agreement > 0.98, "agreement " + agreement);

            int frames = 20;
            long t0 = System.nanoTime();
            long changedTotal = 0;
            for (int i = 0; i < frames; i++) {
                BufferedImage frame = scene.renderStatic(w, h); // cached-static path (production backdrop)
                int[] data;
                if (frame.getType() == BufferedImage.TYPE_INT_ARGB
                        && frame.getRaster().getDataBuffer() instanceof java.awt.image.DataBufferInt dbi
                        && dbi.getData().length == w * h) {
                    data = dbi.getData(); // direct typed-buffer path (production fast path)
                } else {
                    data = mapper.scratch(w * h);
                    frame.getRGB(0, 0, w, h, data, 0, w);
                }
                SegmentFrameStore.Frame f = StreamedImageMap.appendTiles(
                        data, w, w / 128, h / 128, mapper, prevTilePixels, store);
                for (boolean c : f.changedTiles) if (c) changedTotal++;
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            double avg = ms / (double) frames;
            System.out.printf("PERF library append pipeline %dx%d: %.1f ms/frame (n=%d, avg changed tiles %.1f)%n",
                    w, h, avg, frames, changedTotal / (double) frames);
            assertTrue(avg < 40, "append pipeline " + avg + "ms/frame at " + w + "x" + h + " exceeds 40ms budget");
            scene.close();
        }
    }
}
