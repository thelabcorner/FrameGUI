package com.thelabcorner.svgstream.api;

/**
 * Visual/logical state of a UI element at the moment of an event.
 */
public enum UiElementState {
    /** Element is neither hovered nor pressed (state carried by LEAVE/RELEASE events). */
    NORMAL,
    /** Pointer aims at the (enabled) element. */
    HOVER,
    /** Element is being activated (state carried by PRESS/CLICK events, and the transient pressed stamp). */
    PRESSED,
    /** Pointer aims at a disabled element. Hover/activation events never fire for disabled elements; this state is visual-only (slate stamp outline). */
    DISABLED
}
