package com.thelabcorner.svgstream.api;

import org.bukkit.entity.Player;

/**
 * A player interaction with one tile of a stream display.
 *
 * @param displayId      stream/display name from {@link StreamConfig#name()}
 * @param player         the clicking player
 * @param tileColumn     0-based column from the display's left edge (front view)
 * @param tileRowFromBottom 0-based row from the display's bottom edge
 * @param tileIndex      row-major tile index from the top-left (0-based)
 */
public record StreamClick(String displayId, Player player, int tileColumn, int tileRowFromBottom, int tileIndex) {
}
