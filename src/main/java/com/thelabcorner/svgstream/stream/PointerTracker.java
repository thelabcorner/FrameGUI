package com.thelabcorner.svgstream.stream;

import com.thelabcorner.svgstream.api.UiButton;
import com.thelabcorner.svgstream.api.UiElementState;
import com.thelabcorner.svgstream.api.UiEventType;
import com.thelabcorner.svgstream.api.UiPointerEvent;
import com.thelabcorner.svgstream.api.UiStats;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Per-handle pointer service: consumes stamped eye/direction snapshots (written
 * on the main thread by the move listener for effectively opted-in players
 * only), runs plane hit-tests and hover transitions on the producer thread,
 * and issues coalesced forced tile resends so the aim tile renders with a
 * per-player crosshair/hover stamp (see {@code StreamedImageMap}).
 *
 * <p>All sends go through the {@link TileSender} seam; production routes to
 * {@code StreamedImageMap.sendTileToPlayer}, i.e.
 * {@code MapUtils.sendImageMap(fakeId, view, seq, List.of(player), null)}.
 * Hover/transition events fire on the producer thread (the {@link #process()
 * process} caller); activation events fire on the thread calling
 * {@link #activateAt}/{@link #triggerClick} (event/caller thread). Handler
 * exceptions are swallowed so a faulty consumer can never break tracking.</p>
 *
 * <p>Pure decisions (hover transitions, debounce, quantization) live in the
 * nested {@link UiPointerStateMachine} so tests can drive the tracker with a
 * stub sender, a fake clock and a proxy player — no server required.</p>
 */
public final class PointerTracker {

    /** Tile resend seam. Production: forced send of one tile (stamped or clean) to one player. */
    @FunctionalInterface
    public interface TileSender {
        void sendTile(Player player, int tileIndex);
    }

    /**
     * Immutable per-player stamp snapshot consulted by the map renderer. Only
     * stamps whose {@link #generation} matches the map's current segment
     * generation (and whose tile matches) are applied; anything else renders clean.
     */
    public static final class StampState {
        public final int tileIndex;
        public final int px;
        public final int pyTop;
        public final String outlineId;
        public final UiElementState outlineState;
        public final int outlineX0;
        public final int outlineY0;
        public final int outlineX1;
        public final int outlineY1;
        public final long generation;

        StampState(final int tileIndex, final int px, final int pyTop,
                   final String outlineId, final UiElementState outlineState,
                   final int outlineX0, final int outlineY0, final int outlineX1, final int outlineY1,
                   final long generation) {
            this.tileIndex = tileIndex;
            this.px = px;
            this.pyTop = pyTop;
            this.outlineId = outlineId;
            this.outlineState = outlineState;
            this.outlineX0 = outlineX0;
            this.outlineY0 = outlineY0;
            this.outlineX1 = outlineX1;
            this.outlineY1 = outlineY1;
            this.generation = generation;
        }
    }

    /** Per-player aim slot: primitives written on the main thread, state owned by the producer thread. */
    static final class AimSlot {
        final UUID id;
        volatile Player player;
        // aim snapshot (guarded by synchronized(this) on capture/process snapshot)
        double ex, ey, ez, dx, dy, dz;
        boolean sneaking;
        long seq;
        // set on the activating thread during dispatch; read by the renderer
        volatile String pressedId;
        volatile long pressedUntilMs;
        // producer-thread confined state
        String hoveredId;
        int lastQx = -1, lastQy = -1, lastTile = -1;
        long lastProcessedSeq = -1;
        long lastFlushMs = -10_000L;
        long lastEpoch = -1;
        boolean pendingDirty;

        AimSlot(final UUID id, final Player player) {
            this.id = id;
            this.player = player;
        }
    }

    private static final class Restore {
        final Player player;
        final int tileIndex;

        Restore(final Player player, final int tileIndex) {
            this.player = player;
            this.tileIndex = tileIndex;
        }
    }

    /** Pure hover/debounce/quantize decisions (Bukkit-free, unit-testable). */
    static final class UiPointerStateMachine {

        /** Result of one hover evaluation at a point. */
        record Transition(String enteredId, String leftId, String hoveredId,
                          UiButton outlineButton, UiElementState outlineState) {
        }

        private UiPointerStateMachine() {
        }

        /** First button containing the point (list order), optionally filtered by id. */
        static UiButton firstAt(final List<UiButton> buttons, final int px, final int pyTop,
                                final Predicate<String> filter) {
            if (buttons == null) {
                return null;
            }
            for (UiButton b : buttons) {
                if (b != null && b.contains(px, pyTop) && (filter == null || filter.test(b.id()))) {
                    return b;
                }
            }
            return null;
        }

        /**
         * Hover transition at a hit point: focus is the first enabled button
         * containing the point; the visual outline falls back to the first
         * disabled button containing it (DISABLED, no ENTER/LEAVE events).
         */
        static Transition transition(final List<UiButton> buttons, final Predicate<String> enabled,
                                     final int px, final int pyTop, final String prevHoveredId) {
            Predicate<String> en = enabled == null ? id -> true : enabled;
            UiButton focus = firstAt(buttons, px, pyTop, en);
            String focusId = focus == null ? null : focus.id();
            String entered = focusId != null && !focusId.equals(prevHoveredId) ? focusId : null;
            String left = prevHoveredId != null && !prevHoveredId.equals(focusId) ? prevHoveredId : null;
            UiButton outline = focus;
            UiElementState state = UiElementState.NORMAL;
            if (focus != null) {
                state = UiElementState.HOVER;
            } else {
                UiButton disabled = firstAt(buttons, px, pyTop, id -> !en.test(id));
                if (disabled != null) {
                    outline = disabled;
                    state = UiElementState.DISABLED;
                }
            }
            return new Transition(entered, left, focusId, outline, state);
        }

        /** True when an activation at {@code nowMs} is at least {@code debounceMs} after {@code lastMs}. */
        static boolean debounceAllows(final long lastMs, final long nowMs, final long debounceMs) {
            return lastMs < 0 || debounceMs <= 0 || nowMs - lastMs >= debounceMs;
        }

        /** Quantizes a continuous pixel coordinate down to a whole pixel. */
        static int quantize(final double v) {
            return (int) Math.floor(v);
        }
    }

    /** Minimum interval between forced sends to one player (coalescing gate). */
    static final long FLUSH_INTERVAL_MS = 50;

    private final String displayId;
    private final double maxInteractDistance;
    private final long clickDebounceMs;
    private final Supplier<WallPlane> planeSupplier;
    private final Supplier<List<UiButton>> buttonsSupplier;
    private final Predicate<String> buttonEnabled;
    private final Predicate<Player> crosshairEnabled;
    private final TileSender tileSender;
    private final LongSupplier clock;
    private final Supplier<Long> generationSupplier;
    private final Supplier<Consumer<UiPointerEvent>> uiHandlerSupplier;
    private final Supplier<Consumer<UiPointerEvent>> uiClickHandlerSupplier;

    private final ConcurrentHashMap<UUID, AimSlot> aimSlots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, StampState> stamps = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastClickByKey = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Restore> pendingRestores = new ConcurrentLinkedQueue<>();
    private volatile boolean stopped;
    private volatile long buttonsEpoch;
    /** Producer-thread confined scratch hit (process only; activation paths allocate their own). */
    private final WallPlane.AimHit producerHit = new WallPlane.AimHit();

    private final AtomicLong forcedSends = new AtomicLong();
    private final AtomicLong restoredSends = new AtomicLong();
    private final AtomicLong stampClones = new AtomicLong();
    private volatile double lastStampMs;
    private final AtomicLong hoverTransitions = new AtomicLong();
    private final AtomicLong clicksDispatched = new AtomicLong();
    private final AtomicBoolean aimDirty = new AtomicBoolean(false);
    private final AtomicBoolean pressedPending = new AtomicBoolean(false);
    private long lastGeneration;
    private boolean generationSeen;
    private boolean slotWorkPending;

    public PointerTracker(final String displayId,
                          final double maxInteractDistance,
                          final long clickDebounceMs,
                          final Supplier<WallPlane> planeSupplier,
                          final Supplier<List<UiButton>> buttonsSupplier,
                          final Predicate<String> buttonEnabled,
                          final Predicate<Player> crosshairEnabled,
                          final TileSender tileSender,
                          final LongSupplier clock,
                          final Supplier<Long> generationSupplier,
                          final Supplier<Consumer<UiPointerEvent>> uiHandlerSupplier,
                          final Supplier<Consumer<UiPointerEvent>> uiClickHandlerSupplier) {
        this.displayId = Objects.requireNonNull(displayId, "displayId");
        this.maxInteractDistance = maxInteractDistance;
        this.clickDebounceMs = clickDebounceMs;
        this.planeSupplier = Objects.requireNonNull(planeSupplier, "planeSupplier");
        this.buttonsSupplier = Objects.requireNonNull(buttonsSupplier, "buttonsSupplier");
        this.buttonEnabled = Objects.requireNonNull(buttonEnabled, "buttonEnabled");
        this.crosshairEnabled = Objects.requireNonNull(crosshairEnabled, "crosshairEnabled");
        this.tileSender = Objects.requireNonNull(tileSender, "tileSender");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.generationSupplier = Objects.requireNonNull(generationSupplier, "generationSupplier");
        this.uiHandlerSupplier = Objects.requireNonNull(uiHandlerSupplier, "uiHandlerSupplier");
        this.uiClickHandlerSupplier = Objects.requireNonNull(uiClickHandlerSupplier, "uiClickHandlerSupplier");
    }

    // ---------------------------------------------------------------- capture (main thread)

    /**
     * Stamps one aim snapshot. Called from the move listener only for
     * effectively opted-in players; cheap (one map lookup + primitive writes).
     */
    public void capture(final Player player,
                        final double ex, final double ey, final double ez,
                        final double dx, final double dy, final double dz,
                        final boolean sneaking) {
        if (stopped || player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        if (id == null) {
            return;
        }
        AimSlot slot = aimSlots.computeIfAbsent(id, k -> new AimSlot(k, player));
        slot.player = player;
        synchronized (slot) {
            slot.ex = ex;
            slot.ey = ey;
            slot.ez = ez;
            slot.dx = dx;
            slot.dy = dy;
            slot.dz = dz;
            slot.sneaking = sneaking;
            slot.seq++;
        }
        aimDirty.set(true);
    }

    // ---------------------------------------------------------------- producer processing

    /**
     * One tracking pass (producer thread): drains queued restores, then for
     * each aim slot applies opt-out cleanup, hover transitions, and the
     * coalesced stamp flush (skipped when the quantized stamp is unchanged).
     */
    public void process(final long nowMs) {
        if (stopped) {
            return;
        }
        long gen = generationSupplier.get();
        boolean genChanged = !generationSeen || gen != lastGeneration;
        if (genChanged) {
            generationSeen = true;
            lastGeneration = gen;
        }
        if (!aimDirty.get() && pendingRestores.isEmpty() && !pressedPending.get() && !genChanged && !slotWorkPending) {
            return;
        }
        aimDirty.set(false);
        Restore restore;
        while ((restore = pendingRestores.poll()) != null) {
            try {
                tileSender.sendTile(restore.player, restore.tileIndex);
                restoredSends.incrementAndGet();
            } catch (Throwable ignored) {
                // sender failures must not kill the producer loop
            }
        }
        boolean anyPending = false;
        for (AimSlot slot : aimSlots.values()) {
            try {
                anyPending |= processSlot(slot, nowMs);
            } catch (Throwable ignored) {
                // per-player isolation: one bad slot must not starve the others
            }
        }
        slotWorkPending = anyPending;
    }

    private boolean processSlot(final AimSlot slot, final long nowMs) {
        Player player = slot.player;
        if (player == null) {
            aimSlots.remove(slot.id, slot);
            return false;
        }
        if (slot.pressedId != null && nowMs >= slot.pressedUntilMs) {
            slot.pressedId = null;
            pressedPending.set(false);
            slot.pendingDirty = true;
        }
        boolean optedIn;
        try {
            optedIn = crosshairEnabled.test(player);
        } catch (Throwable t) {
            optedIn = false;
        }
        long seq;
        double ex, ey, ez, dx, dy, dz;
        boolean sneaking;
        synchronized (slot) {
            seq = slot.seq;
            ex = slot.ex;
            ey = slot.ey;
            ez = slot.ez;
            dx = slot.dx;
            dy = slot.dy;
            dz = slot.dz;
            sneaking = slot.sneaking;
        }
        long generation = generationSupplier.get();
        StampState stamp = stamps.get(slot.id);
        boolean generationStale = stamp != null && stamp.generation != generation;
        if (!optedIn) {
            if (slot.hoveredId != null) {
                fireUi(player, slot.hoveredId, UiEventType.LEAVE, UiElementState.NORMAL,
                        slot.lastQx, slot.lastQy, slot.lastTile);
                hoverTransitions.incrementAndGet();
                slot.hoveredId = null;
            }
            if (stamp != null) {
                stamps.remove(slot.id, stamp);
                tileSender.sendTile(player, stamp.tileIndex);
                restoredSends.incrementAndGet();
            }
            aimSlots.remove(slot.id, slot);
            return false;
        }
        long epoch = buttonsEpoch;
        if (seq == slot.lastProcessedSeq && !slot.pendingDirty && slot.lastEpoch == epoch && !generationStale) {
            return slot.pendingDirty;
        }
        WallPlane plane = planeSupplier.get();
        boolean hit = false;
        int qx = -1, qy = -1, tile = -1;
        if (plane != null && !sneaking
                && WallPlane.intersect(plane, ex, ey, ez, dx, dy, dz, maxInteractDistance, producerHit)) {
            hit = true;
            qx = Math.max(0, Math.min(UiPointerStateMachine.quantize(producerHit.px), plane.widthPx() - 1));
            qy = Math.max(0, Math.min(UiPointerStateMachine.quantize(producerHit.pyTop), plane.heightPx() - 1));
            tile = producerHit.tileIndex;
        }
        List<UiButton> buttons = buttonsSupplier.get();
        if (buttons == null) {
            buttons = List.of();
        }
        UiButton outlineButton = null;
        UiElementState outlineState = UiElementState.NORMAL;
        if (hit) {
            UiPointerStateMachine.Transition tr =
                    UiPointerStateMachine.transition(buttons, buttonEnabled, qx, qy, slot.hoveredId);
            if (tr.leftId() != null) {
                fireUi(player, tr.leftId(), UiEventType.LEAVE, UiElementState.NORMAL, qx, qy, tile);
                hoverTransitions.incrementAndGet();
            }
            if (tr.enteredId() != null) {
                fireUi(player, tr.enteredId(), UiEventType.ENTER, UiElementState.HOVER, qx, qy, tile);
                hoverTransitions.incrementAndGet();
            }
            slot.hoveredId = tr.hoveredId();
            outlineButton = tr.outlineButton();
            outlineState = tr.outlineState();
            slot.lastQx = qx;
            slot.lastQy = qy;
            slot.lastTile = tile;
        } else if (slot.hoveredId != null) {
            fireUi(player, slot.hoveredId, UiEventType.LEAVE, UiElementState.NORMAL,
                    slot.lastQx, slot.lastQy, slot.lastTile);
            hoverTransitions.incrementAndGet();
            slot.hoveredId = null;
        }
        slot.lastProcessedSeq = seq;
        slot.lastEpoch = epoch;
        StampState desired = null;
        if (hit) {
            desired = new StampState(tile, qx, qy,
                    outlineButton == null ? null : outlineButton.id(),
                    outlineButton == null ? UiElementState.NORMAL : outlineState,
                    outlineButton == null ? 0 : outlineButton.x0(),
                    outlineButton == null ? 0 : outlineButton.y0(),
                    outlineButton == null ? 0 : outlineButton.x1(),
                    outlineButton == null ? 0 : outlineButton.y1(),
                    generation);
        }
        boolean unchanged = desired == null ? stamp == null : stamp != null && sameStamp(stamp, desired);
        if (unchanged) {
            slot.pendingDirty = false;
            return false;
        }
        if (!generationStale && nowMs - slot.lastFlushMs < FLUSH_INTERVAL_MS) {
            slot.pendingDirty = true;
            return true;
        }
        int oldTile = stamp == null ? -1 : stamp.tileIndex;
        if (desired != null) {
            stamps.put(slot.id, desired);
            tileSender.sendTile(player, desired.tileIndex);
            forcedSends.incrementAndGet();
            if (oldTile >= 0 && oldTile != desired.tileIndex) {
                tileSender.sendTile(player, oldTile);
                restoredSends.incrementAndGet();
            }
        } else {
            stamps.remove(slot.id);
            if (oldTile >= 0) {
                tileSender.sendTile(player, oldTile);
                restoredSends.incrementAndGet();
            }
        }
        slot.lastFlushMs = nowMs;
        slot.pendingDirty = false;
        return slot.pendingDirty;
    }

    private static boolean sameStamp(final StampState a, final StampState b) {
        return a.tileIndex == b.tileIndex && a.px == b.px && a.pyTop == b.pyTop
                && Objects.equals(a.outlineId, b.outlineId) && a.outlineState == b.outlineState
                && a.outlineX0 == b.outlineX0 && a.outlineY0 == b.outlineY0
                && a.outlineX1 == b.outlineX1 && a.outlineY1 == b.outlineY1
                && a.generation == b.generation;
    }

    // ---------------------------------------------------------------- activation

    /**
     * Synchronous hit-test + activation for listeners (any thread; typically
     * the event thread). Returns true only when an enabled, non-debounced
     * button was hit (PRESS/CLICK/RELEASE dispatched).
     */
    public boolean activateAt(final Player player,
                              final double ex, final double ey, final double ez,
                              final double dx, final double dy, final double dz,
                              final boolean sneaking) {
        if (stopped || player == null || sneaking) {
            return false;
        }
        boolean optedIn;
        try {
            optedIn = crosshairEnabled.test(player);
        } catch (Throwable t) {
            optedIn = false;
        }
        if (!optedIn) {
            return false;
        }
        WallPlane plane = planeSupplier.get();
        if (plane == null) {
            return false;
        }
        WallPlane.AimHit hit = new WallPlane.AimHit();
        if (!WallPlane.intersect(plane, ex, ey, ez, dx, dy, dz, maxInteractDistance, hit)) {
            return false;
        }
        int qx = Math.max(0, Math.min(UiPointerStateMachine.quantize(hit.px), plane.widthPx() - 1));
        int qy = Math.max(0, Math.min(UiPointerStateMachine.quantize(hit.pyTop), plane.heightPx() - 1));
        List<UiButton> buttons = buttonsSupplier.get();
        if (buttons == null || buttons.isEmpty()) {
            return false;
        }
        UiButton btn = UiPointerStateMachine.firstAt(buttons, qx, qy, buttonEnabled);
        if (btn == null) {
            return false;
        }
        return dispatchClick(player, btn, qx, qy, hit.tileIndex);
    }

    /**
     * Programmatic activation by button id (server-initiated; ignores the
     * per-player crosshair opt-in but still requires enabled + debounce).
     * Events carry the button center.
     */
    public boolean triggerClick(final Player player, final String elementId) {
        if (stopped || player == null || elementId == null) {
            return false;
        }
        List<UiButton> buttons = buttonsSupplier.get();
        if (buttons == null || buttons.isEmpty()) {
            return false;
        }
        UiButton btn = null;
        for (UiButton b : buttons) {
            if (b != null && elementId.equals(b.id())) {
                btn = b;
                break;
            }
        }
        if (btn == null) {
            return false;
        }
        int cx = (int) Math.round(btn.centerX());
        int cy = (int) Math.round(btn.centerY());
        int tile = -1;
        WallPlane plane = planeSupplier.get();
        if (plane != null) {
            tile = tileAt(plane, cx, cy);
        }
        return dispatchClick(player, btn, cx, cy, tile);
    }

    private static int tileAt(final WallPlane plane, final int px, final int pyTop) {
        int col = Math.max(0, Math.min(px / 128, plane.tilesX() - 1));
        int row = Math.max(0, Math.min(pyTop / 128, plane.tilesY() - 1));
        return row * plane.tilesX() + col;
    }

    /**
     * Single activation choke point: enabled check, shared per-player-per-element
     * debounce, then PRESS (uiHandler) -&gt; CLICK (uiClickHandler) -&gt; RELEASE
     * (uiHandler). The pressed stamp id is published for the dispatch duration
     * so a concurrent render can show the pressed outline.
     */
    public boolean dispatchClick(final Player player, final UiButton button,
                                 final int px, final int pyTop, final int tileIndex) {
        if (stopped || player == null || button == null) {
            return false;
        }
        boolean enabled;
        try {
            enabled = buttonEnabled.test(button.id());
        } catch (Throwable t) {
            enabled = false;
        }
        if (!enabled) {
            return false;
        }
        UUID pid = player.getUniqueId();
        if (pid == null) {
            return false;
        }
        long now = clock.getAsLong();
        String key = pid + "|" + button.id();
        Long last = lastClickByKey.get(key);
        if (!UiPointerStateMachine.debounceAllows(last == null ? -1L : last, now, clickDebounceMs)) {
            return false;
        }
        lastClickByKey.put(key, now);
        AimSlot slot = aimSlots.get(pid);
        if (slot != null) {
            slot.pressedId = button.id();
            slot.pressedUntilMs = clock.getAsLong() + 180L;
        }
        try {
            fireUi(player, button.id(), UiEventType.PRESS, UiElementState.PRESSED, px, pyTop, tileIndex);
            fireClick(player, button.id(), UiEventType.CLICK, UiElementState.PRESSED, px, pyTop, tileIndex);
            fireUi(player, button.id(), UiEventType.RELEASE, UiElementState.NORMAL, px, pyTop, tileIndex);
        } finally {
            if (slot != null) {
                // Linger briefly so the pressed outline is visible in at
                // least one delivered frame; process() clears on expiry.
                slot.pressedUntilMs = clock.getAsLong() + 180L;
                pressedPending.set(true);
                aimDirty.set(true);
            }
        }
        clicksDispatched.incrementAndGet();
        return true;
    }

    private void fireUi(final Player player, final String elementId, final UiEventType type,
                        final UiElementState state, final int px, final int pyTop, final int tileIndex) {
        Consumer<UiPointerEvent> handler;
        try {
            handler = uiHandlerSupplier.get();
        } catch (Throwable t) {
            return;
        }
        if (handler == null) {
            return;
        }
        try {
            handler.accept(new UiPointerEvent(displayId, player, elementId, type, state, px, pyTop, tileIndex));
        } catch (Throwable ignored) {
            // consumer faults must never break tracking or the event loop
        }
    }

    private void fireClick(final Player player, final String elementId, final UiEventType type,
                           final UiElementState state, final int px, final int pyTop, final int tileIndex) {
        Consumer<UiPointerEvent> handler;
        try {
            handler = uiClickHandlerSupplier.get();
        } catch (Throwable t) {
            return;
        }
        if (handler == null) {
            return;
        }
        try {
            handler.accept(new UiPointerEvent(displayId, player, elementId, type, state, px, pyTop, tileIndex));
        } catch (Throwable ignored) {
            // consumer faults must never break tracking or the event loop
        }
    }

    // ---------------------------------------------------------------- lifecycle / renderer queries

    /**
     * Drops all pointer state for a player (quit cleanup). No LEAVE fires for a
     * quit player; a clean-tile restore is queued and drained by the next
     * {@link #process} pass (a no-op send if the producer has stopped).
     */
    public void clearPlayer(final Player player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        if (id == null) {
            return;
        }
        aimSlots.remove(id);
        StampState stamp = stamps.remove(id);
        if (stamp != null) {
            pendingRestores.add(new Restore(player, stamp.tileIndex));
        }
        String prefix = id + "|";
        lastClickByKey.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /** Terminal stop: clears all slots/stamps/queues; later calls are no-ops. */
    public void stop() {
        stopped = true;
        aimSlots.clear();
        stamps.clear();
        pendingRestores.clear();
        lastClickByKey.clear();
    }

    public boolean isStopped() {
        return stopped;
    }

    /** Marks buttons/plane-derived state dirty so the next pass re-evaluates every slot. */
    public void invalidate() {
        buttonsEpoch++;
        aimDirty.set(true);
    }

    /** Stamp for (player, tile, generation), or null when it does not apply (renderer renders clean). */
    public StampState stampFor(final UUID playerId, final int tileIndex, final long generation) {
        if (playerId == null) {
            return null;
        }
        StampState s = stamps.get(playerId);
        if (s == null || s.tileIndex != tileIndex || s.generation != generation) {
            return null;
        }
        return s;
    }

    /** Currently pressed element for a player (transient, during dispatch), or null. */
    public String pressedIdFor(final UUID playerId) {
        if (playerId == null) {
            return null;
        }
        AimSlot slot = aimSlots.get(playerId);
        if (slot == null || slot.pressedId == null) {
            return null;
        }
        return clock.getAsLong() < slot.pressedUntilMs ? slot.pressedId : null;
    }

    /** Records one renderer stamp clone (counter + last cost). Called off the producer thread. */
    public void recordStampClone(final double stampMs) {
        stampClones.incrementAndGet();
        lastStampMs = stampMs;
    }

    /** Counters snapshot for {@link UiStats}. */
    public UiStats snapshotStats(final boolean interactionEnabled) {
        return new UiStats(interactionEnabled, aimSlots.size(),
                forcedSends.get(), restoredSends.get(), stampClones.get(),
                lastStampMs, hoverTransitions.get(), clicksDispatched.get());
    }
}
