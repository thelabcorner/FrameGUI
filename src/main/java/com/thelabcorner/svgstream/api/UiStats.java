package com.thelabcorner.svgstream.api;

/**
 * Interactive-UI counters snapshot for one stream (see {@link StreamHandle#uiStats()}).
 *
 * @param interactionEnabled config gate state ({@link StreamConfig#interactionEnabled()})
 * @param aimedPlayers       players with a live aim slot (opted in and tracked)
 * @param forcedSends        stamped-tile resends forced to aiming players
 * @param restoredSends      clean-tile resends restoring a previously stamped tile
 * @param stampClones        per-player tile clones stamped at render time
 * @param lastStampMs        wall-clock cost of the most recent stamp (clone + draw)
 * @param hoverTransitions   ENTER+LEAVE transitions dispatched since open
 * @param clicksDispatched   completed activations (PRESS/CLICK/RELEASE sequences) since open
 */
public record UiStats(boolean interactionEnabled, int aimedPlayers,
                      long forcedSends, long restoredSends, long stampClones,
                      double lastStampMs, long hoverTransitions, long clicksDispatched) {
}
