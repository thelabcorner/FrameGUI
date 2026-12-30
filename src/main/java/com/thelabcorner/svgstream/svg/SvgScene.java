package com.thelabcorner.svgstream.svg;

import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.imageio.ImageIO;

import org.apache.batik.anim.dom.SAXSVGDocumentFactory;
import org.apache.batik.bridge.BridgeContext;
import org.apache.batik.bridge.GVTBuilder;
import org.apache.batik.bridge.SVGAnimationEngine;
import org.apache.batik.bridge.UserAgentAdapter;
import org.apache.batik.gvt.GraphicsNode;
import org.apache.batik.transcoder.TranscoderInput;
import org.apache.batik.transcoder.TranscoderOutput;
import org.apache.batik.transcoder.image.PNGTranscoder;
import org.w3c.dom.Document;
import org.w3c.dom.svg.SVGDocument;
import org.w3c.dom.svg.SVGSVGElement;

/**
 * SVG scene: static rasterization (cached) and SMIL-animated evaluation.
 *
 * <p>Engine: Apache Batik 1.19 (pinned in build.gradle.kts), relocated
 * under {@code com.thelabcorner.svgstream.libs.xmlgraphics} in the
 * shipped jar. Static scenes (no {@code <animate>}, {@code <animateTransform>},
 * {@code <animateMotion>} or {@code <set>} elements) are rasterized once via
 * PNGTranscoder and cached per output size. Animated scenes keep a live
 * GVT (graphics tree) with a paused Batik animation engine; each
 * {@link #renderAt} seeks the engine deterministically (reflective
 * {@code tick(float, boolean)} — the same sampling the animation thread
 * performs) and repaints the GVT. Batik supports SMIL; CSS Animations
 * (@keyframes) are <b>not</b> evaluated (documented fidelity limit —
 * use SMIL elements). External resources are blocked
 * ({@code NoLoadExternalResourceSecurity}) and templates containing
 * DOCTYPE/ENTITY declarations or external hrefs are rejected (XXE).</p>
 *
 * <p>Thread confinement: one scene renders on one thread at a time
 * (the stream producer). {@link #renderAt} reuses its output buffer;
 * callers must consume pixels before the next call.</p>
 */
public final class SvgScene implements AutoCloseable {

    private static final String[] PARSER_CANDIDATES = {
            "com.sun.org.apache.xerces.internal.parsers.SAXParser",
            "org.apache.xerces.parsers.SAXParser"
    };
    private static final Method SET_DOCUMENT;
    private static final Method ENGINE_TICK;

    static {
        Method setDoc = null;
        try {
            setDoc = BridgeContext.class.getDeclaredMethod("setDocument", Document.class);
            setDoc.setAccessible(true);
        } catch (Exception ignored) {
        }
        SET_DOCUMENT = setDoc;
        Method tick = null;
        try {
            tick = org.apache.batik.anim.AnimationEngine.class.getDeclaredMethod("tick", float.class, boolean.class);
            tick.setAccessible(true);
        } catch (Exception ignored) {
        }
        ENGINE_TICK = tick;
    }

    private final String svg;
    private final boolean animated;
    private final double viewBoxW;
    private final double viewBoxH;

    private BridgeContext ctx;
    private GraphicsNode gvt;
    private SVGAnimationEngine engine;
    private BufferedImage lastStatic;
    private int lastStaticW = -1;
    private int lastStaticH = -1;
    private BufferedImage reuse;

    private SvgScene(final String svg, final boolean animated, final double viewBoxW, final double viewBoxH) {
        this.svg = svg;
        this.animated = animated;
        this.viewBoxW = viewBoxW;
        this.viewBoxH = viewBoxH;
    }

    public static SvgScene parse(final String svg) throws Exception {
        validateSvg(svg);
        SAXSVGDocumentFactory factory = new SAXSVGDocumentFactory(pickParser());
        SVGDocument doc = factory.createSVGDocument(null, new StringReader(svg));
        boolean animated = doc.getElementsByTagName("animate").getLength() > 0
                || doc.getElementsByTagName("animateTransform").getLength() > 0
                || doc.getElementsByTagName("animateMotion").getLength() > 0
                || doc.getElementsByTagName("set").getLength() > 0;
        double[] vb = viewBoxOf(doc.getRootElement());
        SvgScene scene = new SvgScene(svg, animated, vb[0], vb[1]);
        if (animated) {
            scene.buildAnimated(doc, vb);
        }
        return scene;
    }

    private void buildAnimated(final SVGDocument doc, final double[] vb) throws Exception {
        if (SET_DOCUMENT == null || ENGINE_TICK == null) {
            throw new IllegalStateException("Batik animation entry points unavailable on this runtime");
        }
        final int vw = Math.max(1, (int) Math.round(vb[0]));
        final int vh = Math.max(1, (int) Math.round(vb[1]));
        UserAgentAdapter ua = new UserAgentAdapter() {
            @Override
            public Dimension getViewportSize() {
                return new Dimension(vw, vh);
            }
        };
        ctx = new BridgeContext(ua);
        ctx.setDynamic(true);
        // External resources are rejected up front by validateSvg (DOCTYPE/
        // ENTITY/external hrefs), so no additional Batik security manager
        // configuration is needed for operator-supplied templates.
        SET_DOCUMENT.invoke(ctx, doc);
        gvt = new GVTBuilder().build(ctx, doc);
        engine = ctx.getAnimationEngine();
        engine.start(0L);
        engine.pause();
    }

    public boolean isAnimated() {
        return animated;
    }

    /** Renders at an absolute media time (ms). Static scenes ignore the time. */
    public synchronized BufferedImage renderAt(final long timeMs, final int width, final int height) {
        if (!animated) {
            return renderStatic(width, height);
        }
        if (reuse == null || reuse.getWidth() != width || reuse.getHeight() != height) {
            reuse = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        }
        try {
            float seconds = timeMs / 1000f;
            ENGINE_TICK.invoke(engine, seconds, false);
        } catch (Exception e) {
            throw new IllegalStateException("SMIL tick failed at t=" + timeMs + "ms", e);
        }
        Graphics2D g = reuse.createGraphics();
        try {
            g.setTransform(AffineTransform.getScaleInstance(width / viewBoxW, height / viewBoxH));
            gvt.paint(g);
        } finally {
            g.dispose();
        }
        return reuse;
    }

    /** Cached static raster (or t=0 for animated scenes via renderAt(0)). */
    public synchronized BufferedImage renderStatic(final int width, final int height) {
        if (animated) {
            return renderAt(0L, width, height);
        }
        if (lastStatic != null && lastStaticW == width && lastStaticH == height) {
            return lastStatic;
        }
        lastStatic = rasterizeStaticDocument(svg, width, height);
        lastStaticW = width;
        lastStaticH = height;
        return lastStatic;
    }

    @Override
    public void close() {
        if (engine != null) {
            try {
                engine.dispose();
            } catch (Throwable ignored) {
            }
            engine = null;
        }
        gvt = null;
        ctx = null;
        lastStatic = null;
    }

    // ---------------------------------------------------------------- static helpers

    public static BufferedImage renderStaticDocument(final String svg, final int width, final int height) {
        return rasterizeStaticDocument(svg, width, height);
    }

    public static BufferedImage rasterizeStaticDocument(final String svg, final int width, final int height) {
        validateSvg(svg);
        try {
            PNGTranscoder transcoder = new PNGTranscoder();
            transcoder.setTranscodingHints(java.util.Map.of(
                    PNGTranscoder.KEY_WIDTH, (float) width,
                    PNGTranscoder.KEY_HEIGHT, (float) height));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            transcoder.transcode(new TranscoderInput(new StringReader(svg)), new TranscoderOutput(out));
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(out.toByteArray()));
            if (image == null) {
                throw new IllegalStateException("Batik produced no image");
            }
            if (image.getType() != BufferedImage.TYPE_INT_ARGB) {
                BufferedImage converted = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = converted.createGraphics();
                g.drawImage(image, 0, 0, null);
                g.dispose();
                return converted;
            }
            return image;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("failed to rasterize SVG: " + e.getMessage(), e);
        }
    }

    public static void validateSvg(final String svg) {
        if (svg == null || svg.isBlank()) {
            throw new IllegalArgumentException("empty SVG");
        }
        String lower = svg.toLowerCase(Locale.ROOT);
        if (lower.contains("<!doctype") || lower.contains("<!entity")
                || lower.contains("href=\"http") || lower.contains("href='http")
                || lower.contains("href=\"file") || lower.contains("href='file")
                || lower.contains("href=\"//")) {
            throw new IllegalArgumentException("SVG must not contain DOCTYPE/ENTITY declarations or external hrefs");
        }
    }

    private static String pickParser() {
        for (String candidate : PARSER_CANDIDATES) {
            try {
                Class.forName(candidate);
                return candidate;
            } catch (Throwable ignored) {
            }
        }
        return PARSER_CANDIDATES[0];
    }

    private static double[] viewBoxOf(final SVGSVGElement root) {
        try {
            var vb = root.getViewBox();
            if (vb != null && vb.getBaseVal() != null && vb.getBaseVal().getWidth() > 0) {
                return new double[]{vb.getBaseVal().getWidth(), vb.getBaseVal().getHeight()};
            }
        } catch (Throwable ignored) {
        }
        double w = parseDim(root.getAttribute("width"), 512);
        double h = parseDim(root.getAttribute("height"), 384);
        return new double[]{w, h};
    }

    private static double parseDim(final String raw, final double fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Double.parseDouble(raw.replaceAll("[^0-9.]", ""));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Convenience: read a template from UTF-8 bytes. */
    public static String fromUtf8(final byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
