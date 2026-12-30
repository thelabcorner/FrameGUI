package com.thelabcorner.svgstream.svg;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SvgSceneTest {

    private static final String STATIC_SVG = """
        <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 200 100" width="200" height="100">
          <defs>
            <linearGradient id="g" x1="0" y1="0" x2="1" y2="0">
              <stop offset="0" stop-color="#FF0000"/>
              <stop offset="1" stop-color="#0000FF"/>
            </linearGradient>
          </defs>
          <rect width="200" height="100" fill="#101828"/>
          <rect x="10" y="10" width="50" height="50" fill="url(#g)"/>
          <text x="100" y="80" font-family="SansSerif" font-size="20" fill="#FFFFFF">Hi</text>
        </svg>
        """;

    private static final String SMIL_SVG = """
        <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 200 100" width="200" height="100">
          <rect width="200" height="100" fill="#101828"/>
          <rect id="box" x="0" y="40" width="20" height="20" fill="#FF0000">
            <animate attributeName="x" values="0;170" dur="2s" repeatCount="indefinite"/>
          </rect>
          <circle cx="100" cy="20" r="10" fill="#00FF00">
            <animate attributeName="opacity" values="1;0" dur="1s" repeatCount="indefinite"/>
          </circle>
        </svg>
        """;

    private static int redX(final BufferedImage img) {
        for (int x = 0; x < img.getWidth(); x++) {
            for (int y = 0; y < img.getHeight(); y++) {
                int rgb = img.getRGB(x, y);
                if (((rgb >> 16) & 0xFF) > 200 && ((rgb >> 8) & 0xFF) < 80 && ((rgb >> 8) & 0xFF) < 80) return x;
            }
        }
        return -1;
    }

    @Test
    void staticSceneRendersAndCaches() throws Exception {
        try (SvgScene scene = SvgScene.parse(STATIC_SVG)) {
            assertFalse(scene.isAnimated());
            BufferedImage img = scene.renderStatic(200, 100);
            assertEquals(200, img.getWidth());
            int c = img.getRGB(20, 20);
            assertTrue(((c >> 16) & 0xFF) > 150, "gradient rect should be reddish at left, got #" + Integer.toHexString(c));
            int bg = img.getRGB(180, 80);
            assertTrue(((bg >> 16) & 0xFF) < 60, "background should be dark");
            assertSame(img, scene.renderStatic(200, 100), "static raster must be cached per size");
        }
    }

    @Test
    void animatedSceneEvaluatesSmilOverTime() throws Exception {
        try (SvgScene scene = SvgScene.parse(SMIL_SVG)) {
            assertTrue(scene.isAnimated());
            assertEquals(0, redX(scene.renderAt(0L, 200, 100)));
            int x500 = redX(scene.renderAt(500L, 200, 100));
            int x1000 = redX(scene.renderAt(1000L, 200, 100));
            int x1500 = redX(scene.renderAt(1500L, 200, 100));
            System.out.printf("SMIL redX: t500=%d t1000=%d t1500=%d%n", x500, x1000, x1500);
            assertTrue(x500 >= 30 && x500 <= 55, "t=0.5s redX expected ~42, got " + x500);
            assertTrue(x1000 >= 75 && x1000 <= 95, "t=1.0s redX expected ~85, got " + x1000);
            assertTrue(x1500 >= 115 && x1500 <= 140, "t=1.5s redX expected ~127, got " + x1500);
            assertEquals(0, redX(scene.renderAt(2000L, 200, 100)), "indefinite repeat wraps at dur");
        }
    }

    @Test
    void staticDocumentHelperAndValidation() {
        BufferedImage img = SvgScene.renderStaticDocument(STATIC_SVG, 200, 100);
        assertEquals(200, img.getWidth());
        try {
            SvgScene.parse("<!DOCTYPE svg [<!ENTITY x \"y\">]><svg xmlns=\"http://www.w3.org/2000/svg\"/>");
            throw new AssertionError("DOCTYPE should be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("DOCTYPE"), expected.getMessage());
        } catch (Exception e) {
            throw new AssertionError("expected IllegalArgumentException, got " + e);
        }
    }
}
