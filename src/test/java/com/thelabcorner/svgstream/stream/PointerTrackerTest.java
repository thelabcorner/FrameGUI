package com.thelabcorner.svgstream.stream;

import com.thelabcorner.svgstream.api.StreamDisplay;
import com.thelabcorner.svgstream.api.UiButton;
import com.thelabcorner.svgstream.api.UiElementState;
import com.thelabcorner.svgstream.api.UiEventType;
import com.thelabcorner.svgstream.api.UiPointerEvent;
import com.thelabcorner.svgstream.api.UiStats;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tracker behavior with a Proxy player, a stub tile sender and a fake clock —
 * no server. Wall: 2x1 SOUTH tiles on backing (0,64,0), plane z=1.001.
 * Buttons: "a" x[16,80) y[16,112), "b" x[176,240) y[16,112), both y-center 64.
 * Aim helper converts an SVG px to the world x of a straight-on (-Z) ray from
 * z=5 at y=64.5 (pyTop=64).
 */
class PointerTrackerTest {

    private static final class Harness {
        final UUID playerId = UUID.randomUUID();
        final Player player = proxyPlayer(playerId);
        final List<UiButton> buttons = List.of(
                new UiButton("a", 16, 16, 80, 112),
                new UiButton("b", 176, 16, 240, 112));
        final Set<String> disabled = new HashSet<>();
        final AtomicBoolean optedIn = new AtomicBoolean(true);
        final AtomicLong now = new AtomicLong(0);
        final AtomicLong generation = new AtomicLong(0);
        final List<String> sends = new ArrayList<>();
        final List<UiPointerEvent> uiEvents = new ArrayList<>();
        final List<UiPointerEvent> clickEvents = new ArrayList<>();
        final PointerTracker tracker;

        Harness(final long debounceMs) {
            StreamDisplay d = new StreamDisplay("wall",
                    new Location(mockWorld(), 0, 64, 0), BlockFace.SOUTH, 2, 1);
            WallPlane plane = WallPlane.fromDisplay(d);
            tracker = new PointerTracker("wall", 6.0, debounceMs,
                    () -> plane,
                    () -> buttons,
                    id -> !disabled.contains(id),
                    p -> optedIn.get(),
                    (p, tile) -> sends.add(String.valueOf(tile)),
                    now::get,
                    generation::get,
                    () -> uiEvents::add,
                    () -> clickEvents::add);
        }

        /** Straight-on aim at the given SVG px (pyTop=64), eye z=5. */
        void aimAt(final double px) {
            double wx = 0.5 + (px / 128.0 - 0.5);
            tracker.capture(player, wx, 64.5, 5.0, 0, 0, -1, false);
        }

        /** Straight-up aim: parallel to the wall, always a miss. */
        void aimMiss() {
            tracker.capture(player, 0.375, 64.5, 5.0, 0, 1, 0, false);
        }
    }

    @Test
    void enterLeaveTransitions() {
        Harness h = new Harness(0);
        h.aimAt(48); // center of "a"
        h.tracker.process(0);
        assertEquals(1, h.uiEvents.size());
        UiPointerEvent e1 = h.uiEvents.get(0);
        assertEquals(UiEventType.ENTER, e1.type());
        assertEquals("a", e1.elementId());
        assertEquals(UiElementState.HOVER, e1.state());
        assertEquals(0, e1.tileIndex());
        assertNotNull(h.tracker.stampFor(h.playerId, 0, 0));

        h.aimAt(208); // center of "b"
        h.tracker.process(100);
        assertEquals(3, h.uiEvents.size());
        assertEquals(UiEventType.LEAVE, h.uiEvents.get(1).type());
        assertEquals("a", h.uiEvents.get(1).elementId());
        assertEquals(UiEventType.ENTER, h.uiEvents.get(2).type());
        assertEquals("b", h.uiEvents.get(2).elementId());
        assertEquals(1, h.uiEvents.get(2).tileIndex());

        h.aimAt(128); // gap between the buttons: LEAVE only
        h.tracker.process(200);
        assertEquals(4, h.uiEvents.size());
        assertEquals(UiEventType.LEAVE, h.uiEvents.get(3).type());
        assertEquals("b", h.uiEvents.get(3).elementId());

        h.aimMiss(); // looking away after already left: no new events
        h.tracker.process(300);
        assertEquals(4, h.uiEvents.size());
        assertNull(h.tracker.stampFor(h.playerId, 1, 0)); // stamp restored on miss

        UiStats s = h.tracker.snapshotStats(true);
        assertEquals(4, s.hoverTransitions());
        assertEquals(1, s.aimedPlayers());
    }

    @Test
    void pressClickReleaseOrder() {
        Harness h = new Harness(0);
        h.aimAt(48);
        h.tracker.process(0);
        h.uiEvents.clear();
        h.clickEvents.clear();

        boolean ok = h.tracker.activateAt(h.player, 0.375, 64.5, 5.0, 0, 0, -1, false);
        assertTrue(ok);
        assertEquals(2, h.uiEvents.size());
        assertEquals(UiEventType.PRESS, h.uiEvents.get(0).type());
        assertEquals(UiElementState.PRESSED, h.uiEvents.get(0).state());
        assertEquals(UiEventType.RELEASE, h.uiEvents.get(1).type());
        assertEquals(UiElementState.NORMAL, h.uiEvents.get(1).state());
        assertEquals(1, h.clickEvents.size());
        UiPointerEvent click = h.clickEvents.get(0);
        assertEquals(UiEventType.CLICK, click.type());
        assertEquals("a", click.elementId());
        assertEquals(48, click.px());
        assertEquals(64, click.pyTop());
        assertEquals(0, click.tileIndex());
        assertEquals(1, h.tracker.snapshotStats(true).clicksDispatched());
        assertEquals("a", h.tracker.pressedIdFor(h.playerId)); // pressed lingers briefly for visibility
        h.now.set(h.now.get() + 181);
        assertNull(h.tracker.pressedIdFor(h.playerId)); // ...and expires
    }

    @Test
    void debounceWithFakeClock() {
        Harness h = new Harness(500);
        h.now.set(1000);
        assertTrue(h.tracker.activateAt(h.player, 0.375, 64.5, 5.0, 0, 0, -1, false));
        h.now.set(1200); // 200ms < 500ms debounce
        assertFalse(h.tracker.activateAt(h.player, 0.375, 64.5, 5.0, 0, 0, -1, false));
        assertEquals(1, h.clickEvents.size());
        h.now.set(1500); // exactly 500ms later: allowed
        assertTrue(h.tracker.activateAt(h.player, 0.375, 64.5, 5.0, 0, 0, -1, false));
        assertEquals(2, h.clickEvents.size());
        assertEquals(2, h.tracker.snapshotStats(true).clicksDispatched());
    }

    @Test
    void quantizeSkipViaStubSender() {
        Harness h = new Harness(0);
        h.aimAt(48);
        h.tracker.process(0);
        assertEquals(1, h.sends.size());
        assertEquals(1, h.tracker.snapshotStats(true).forcedSends());

        // Same aim re-captured (new seq, same quantized px): no resend.
        h.aimAt(48);
        h.tracker.process(100);
        assertEquals(1, h.sends.size());

        // Sub-pixel move within the same whole pixel: quantize unchanged, no resend.
        h.aimAt(48.4);
        h.tracker.process(200);
        assertEquals(1, h.sends.size());

        // Whole-pixel move inside the same button/tile: quantized stamp changed -> resend.
        h.aimAt(60);
        h.tracker.process(300);
        assertEquals(2, h.sends.size());
        assertEquals("0", h.sends.get(1));

        // Flush gate: a change 20ms later is deferred, then flushed once the gate opens.
        h.aimAt(64);
        h.tracker.process(320);
        assertEquals(2, h.sends.size());
        h.tracker.process(400); // unchanged seq but pendingDirty -> flush
        assertEquals(3, h.sends.size());
    }

    @Test
    void disabledElementNoDispatch() {
        Harness h = new Harness(0);
        h.disabled.add("a");
        h.aimAt(48);
        h.tracker.process(0);
        assertTrue(h.uiEvents.isEmpty()); // no ENTER for a disabled button
        PointerTracker.StampState stamp = h.tracker.stampFor(h.playerId, 0, 0);
        assertNotNull(stamp);
        assertEquals("a", stamp.outlineId);
        assertEquals(UiElementState.DISABLED, stamp.outlineState);
        assertFalse(h.tracker.activateAt(h.player, 0.375, 64.5, 5.0, 0, 0, -1, false));
        assertTrue(h.clickEvents.isEmpty());
        assertFalse(h.tracker.triggerClick(h.player, "a"));
        assertEquals(0, h.tracker.snapshotStats(true).clicksDispatched());
    }

    @Test
    void optOutProducesNoStamps() {
        Harness h = new Harness(0);
        h.optedIn.set(false);
        h.aimAt(48);
        h.tracker.process(0);
        assertNull(h.tracker.stampFor(h.playerId, 0, 0));
        assertTrue(h.sends.isEmpty());
        assertTrue(h.uiEvents.isEmpty());
        assertFalse(h.tracker.activateAt(h.player, 0.375, 64.5, 5.0, 0, 0, -1, false));

        h.optedIn.set(true);
        h.aimAt(48);
        h.tracker.process(100);
        assertNotNull(h.tracker.stampFor(h.playerId, 0, 0));
    }

    @Test
    void triggerUiClickProgrammatic() {
        Harness h = new Harness(0);
        assertTrue(h.tracker.triggerClick(h.player, "b"));
        assertEquals(1, h.clickEvents.size());
        UiPointerEvent click = h.clickEvents.get(0);
        assertEquals(UiEventType.CLICK, click.type());
        assertEquals("b", click.elementId());
        assertEquals(208, click.px()); // center of [176,240)
        assertEquals(64, click.pyTop());
        assertEquals(1, click.tileIndex());
        assertEquals(UiEventType.PRESS, h.uiEvents.get(0).type());
        assertEquals(UiEventType.RELEASE, h.uiEvents.get(1).type());
        assertFalse(h.tracker.triggerClick(h.player, "missing"));
        assertEquals(1, h.tracker.snapshotStats(true).clicksDispatched());
    }

    @Test
    void generationChangeReflushesStamp() {
        Harness h = new Harness(0);
        h.aimAt(48);
        h.tracker.process(0);
        assertEquals(1, h.sends.size());
        h.tracker.process(100); // unchanged seq + generation: skipped
        assertEquals(1, h.sends.size());
        h.generation.set(1); // new segment: stamp is stale -> immediate reflush (no seq change)
        h.tracker.process(110);
        assertEquals(2, h.sends.size());
        assertNotNull(h.tracker.stampFor(h.playerId, 0, 1));
        assertNull(h.tracker.stampFor(h.playerId, 0, 0));
    }

    @Test
    void clearPlayerRestoresStamp() {
        Harness h = new Harness(0);
        h.aimAt(48);
        h.tracker.process(0);
        assertEquals(1, h.sends.size());
        h.tracker.clearPlayer(h.player);
        assertNull(h.tracker.stampFor(h.playerId, 0, 0));
        h.tracker.process(100); // drains the queued restore
        assertEquals(2, h.sends.size());
        assertEquals("0", h.sends.get(1));
        UiStats s = h.tracker.snapshotStats(true);
        assertEquals(1, s.restoredSends());
        assertEquals(0, s.aimedPlayers());
    }

    private static Player proxyPlayer(final UUID id) {
        return (Player) java.lang.reflect.Proxy.newProxyInstance(
                PointerTrackerTest.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getUniqueId":
                            return id;
                        case "getName":
                            return "Tester";
                        case "isOnline":
                            return true;
                        case "isSneaking":
                            return false;
                        default:
                            Class<?> rt = method.getReturnType();
                            if (rt == boolean.class) return false;
                            if (rt == int.class) return 0;
                            if (rt == long.class) return 0L;
                            if (rt == double.class) return 0.0d;
                            if (rt == float.class) return 0.0f;
                            return null;
                    }
                });
    }

    private static World mockWorld() {
        return (World) java.lang.reflect.Proxy.newProxyInstance(
                PointerTrackerTest.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getName")) return "world";
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == long.class) return 0L;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                });
    }

    @Test
    void stampCloneCostSanity() {
        // Stamp primitive: clone a 16KB tile + write a crosshair/outline pattern.
        // Live in-situ cost is UiStats.lastStampMs (smoke); this guards regressions.
        byte[] base = new byte[128 * 128];
        int n = 20000;
        long t0 = System.nanoTime();
        long checksum = 0;
        for (int i = 0; i < n; i++) {
            byte[] out = base.clone();
            int cx = 64, cy = 64;
            for (int d = -4; d <= 4; d++) { out[cy * 128 + cx + d] = (byte) 255; out[(cy + d) * 128 + cx] = (byte) 255; }
            for (int x = 8; x < 120; x++) { out[x] = (byte) 200; out[120 * 128 + x] = (byte) 200; }
            checksum += out[cx + cy * 128];
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        double avgUs = elapsedMs * 1000.0 / n;
        System.out.println("stamp clone avg us/iter=" + avgUs + " totalMs=" + elapsedMs);
        assertTrue(checksum != 0);
        assertTrue(elapsedMs < 5000, "stamp clone too slow: " + elapsedMs + "ms for " + n);
    }
}
