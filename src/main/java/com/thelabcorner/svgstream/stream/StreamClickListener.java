package com.thelabcorner.svgstream.stream;

import com.thelabcorner.svgstream.api.StreamClick;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;

import java.util.Optional;

/**
 * Routes tile clicks on managed stream frames to their handles (STEMCraft
 * ImageMapService pattern). Managed frames are always click-cancelled so
 * players cannot rotate them (repeated interacts spin frames in 45°
 * steps — the rotated-wall failure class).
 */
public final class StreamClickListener implements Listener {

    private final SvgStreamApiImpl api;

    public StreamClickListener(final SvgStreamApiImpl api) {
        this.api = api;
    }

    @EventHandler
    public void onInteract(final PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        if (!(event.getRightClicked() instanceof ItemFrame frame)) {
            return;
        }
        ItemStack item = frame.getItem();
        if (item == null || !(item.getItemMeta() instanceof MapMeta meta) || !meta.hasMapView()) {
            return;
        }
        int mapId = meta.getMapView().getId();
        for (StreamHandleImpl handle : api.handlesSnapshot()) {
            Optional<StreamClick> click = handle.resolveClick(mapId, event.getPlayer());
            if (click.isPresent()) {
                // UI activation first (shared debounce); only an enabled-button
                // hit is consumed here — otherwise the legacy tile click below
                // runs unchanged (back-compat).
                if (handle.tryActivateCurrent(event.getPlayer())) {
                    event.setCancelled(true);
                    return;
                }
                event.setCancelled(true);
                handle.deliverClick(click.get());
                return;
            }
        }
    }
}
