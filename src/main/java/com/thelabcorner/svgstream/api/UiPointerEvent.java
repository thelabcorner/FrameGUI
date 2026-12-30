package com.thelabcorner.svgstream.api;

import org.bukkit.entity.Player;

import java.util.Objects;

/**
 * One pointer interaction with a UI element on a stream display.
 *
 * <p>Threading contract: hover transition events ({@link UiEventType#ENTER},
 * {@link UiEventType#LEAVE}) fire on the stream's producer thread; activation
 * events ({@link UiEventType#PRESS}, {@link UiEventType#CLICK},
 * {@link UiEventType#RELEASE}) fire on the event thread (interact/entity
 * clicks) or the caller thread (programmatic triggers). Handlers must hop
 * threads themselves for Bukkit/game calls.</p>
 *
 * @param displayId  stream/display name from {@link StreamConfig#name()}
 * @param player     the aiming/activating player
 * @param elementId  button id from {@link UiButton#id()} (non-null for all events the tracker emits)
 * @param type       event kind
 * @param state      element state at dispatch time
 * @param px         hit x in SVG pixels from the wall's left edge (quantized to whole pixels)
 * @param pyTop      hit y in SVG pixels from the wall's top edge (quantized to whole pixels)
 * @param tileIndex  row-major tile index of the hit, or -1 when unknown (e.g. programmatic trigger before placement)
 */
public record UiPointerEvent(String displayId, Player player, String elementId,
                             UiEventType type, UiElementState state,
                             int px, int pyTop, int tileIndex) {

    public UiPointerEvent {
        Objects.requireNonNull(displayId, "displayId");
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(state, "state");
    }
}
