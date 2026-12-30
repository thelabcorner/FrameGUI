package com.thelabcorner.svgstream.stream;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;

/**
 * Feeds the per-handle {@link PointerTracker}s:
 *
 * <ul>
 *   <li>a 100 ms poll stamps eye/direction primitives into aim slots
 *       <b>only</b> for effectively opted-in players on interaction-enabled
 *       handles (spectators are never sampled; look-only move packets are
 *       not relied on, so this also works for translated clients);</li>
 *   <li>right-click (and left-click only where configured) attempts synchronous
 *       UI activation — the event is cancelled with both uses DENIED only on an
 *       enabled-button hit; sneaking always passes through;</li>
 *   <li>quit clears pointer state on every handle.</li>
 * </ul>
 *
 * <p>Main-thread cost when interaction is disabled: spectators short-circuit,
 * an unchanged look/position pair short-circuits, and the remaining work is a
 * per-handle effective-opt-in lookup. Allocations (eye location/vector) happen
 * only after at least one handle opted the player in.</p>
 */
public final class StreamPointerListener implements Listener {

    private final SvgStreamApiImpl api;

    public StreamPointerListener(final SvgStreamApiImpl api) {
        this.api = api;
    }

    /** Starts the 100 ms aim-sampling poll (opted-in players only; auto-cancelled on plugin disable). */
    public void startPolling(final org.bukkit.plugin.Plugin plugin) {
        org.bukkit.Bukkit.getScheduler().runTaskTimer(plugin, this::pollAim, 2L, 2L);
    }

    private void pollAim() {
        for (StreamHandleImpl handle : api.handlesSnapshot()) {
            if (!handle.streamConfig().interactionEnabled()) {
                continue;
            }
            for (Player player : org.bukkit.Bukkit.getOnlinePlayers()) {
                if (player.getGameMode() == GameMode.SPECTATOR) {
                    continue;
                }
                if (!handle.isCrosshairEnabled(player)) {
                    continue;
                }
                Location eye = player.getEyeLocation();
                Vector dir = eye.getDirection();
                handle.captureAim(player, eye.getX(), eye.getY(), eye.getZ(),
                        dir.getX(), dir.getY(), dir.getZ(), player.isSneaking());
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteract(final PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) { // null-safe: only the main hand activates
            return;
        }
        Action action = event.getAction();
        boolean right = action == Action.RIGHT_CLICK_BLOCK || action == Action.RIGHT_CLICK_AIR;
        boolean left = action == Action.LEFT_CLICK_BLOCK || action == Action.LEFT_CLICK_AIR;
        if (!right && !left) {
            return;
        }
        Player player = event.getPlayer();
        if (player.isSneaking()) { // sneak = pass-through (block use etc.)
            return;
        }
        if (player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        Location eye = player.getEyeLocation();
        Vector dir = eye.getDirection();
        for (StreamHandleImpl handle : api.handlesSnapshot()) {
            if (!handle.isCrosshairEnabled(player)) {
                continue;
            }
            if (left && !handle.streamConfig().activateOnLeftClick()) {
                continue;
            }
            if (handle.tryActivateAt(player, eye.getX(), eye.getY(), eye.getZ(),
                    dir.getX(), dir.getY(), dir.getZ(), false)) {
                event.setCancelled(true);
                event.setUseItemInHand(Event.Result.DENY);
                event.setUseInteractedBlock(Event.Result.DENY);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(final org.bukkit.event.player.PlayerJoinEvent event) {
        // Seed the manager's per-player known-set with live fake ids and
        // pre-deliver current tiles: until upstream seeds it (~1s after
        // join) the manager swaps without delivering data first, tearing
        // tiles on the client. Seeding routes first swaps through the
        // ordered immediate-delivery path in StreamedImageMap.
        java.util.List<StreamHandleImpl> handles = api.handlesSnapshot();
        java.util.Set<Integer> live = new java.util.HashSet<>();
        for (StreamHandleImpl handle : handles) {
            live.addAll(handle.liveFakeMapIds());
        }
        if (!live.isEmpty()) {
            StreamHandleImpl.seedManagerKnown(event.getPlayer(), live);
        }
        for (StreamHandleImpl handle : handles) {
            try {
                handle.deliverCurrentFrame(event.getPlayer());
            } catch (Throwable ignored) {
                // join-path best effort only
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final PlayerQuitEvent event) {
        Player player = event.getPlayer();
        for (StreamHandleImpl handle : api.handlesSnapshot()) {
            handle.clearPointerPlayer(player);
        }
    }
}
