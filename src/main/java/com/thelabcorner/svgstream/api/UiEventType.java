package com.thelabcorner.svgstream.api;

/**
 * Pointer event kinds delivered to {@link StreamHandle} UI handlers.
 *
 * <p>Threading contract: {@link #ENTER} and {@link #LEAVE} fire on the
 * stream's producer thread. {@link #PRESS}, {@link #RELEASE} and
 * {@link #CLICK} fire on the thread that caused the activation — the server
 * event thread for interact/entity clicks, or the caller thread for
 * programmatic {@link StreamHandle#triggerUiClick} calls. Handlers must hop
 * threads themselves for Bukkit/game calls.</p>
 */
public enum UiEventType {
    /** Pointer moved onto an element (hover begins). Producer thread. */
    ENTER,
    /** Pointer moved off an element (hover ends). Producer thread. */
    LEAVE,
    /** Activation press on an element (first of PRESS/CLICK/RELEASE). Event/caller thread. */
    PRESS,
    /** Activation release (last of PRESS/CLICK/RELEASE). Event/caller thread. */
    RELEASE,
    /** Completed activation. Delivered to the click handler. Event/caller thread. */
    CLICK
}
