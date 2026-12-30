package com.thelabcorner.svgstream.api;

import org.bukkit.Location;
import org.bukkit.block.BlockFace;

/**
 * A placed stream display definition (mirrors STEMCraft's ImageMapDisplay
 * shape): the backing block is the display's bottom-left block as seen
 * from the front, and {@code facing} is the direction the display faces
 * (toward the viewer).
 */
public record StreamDisplay(String id, Location backingBlock, BlockFace facing, int tilesX, int tilesY) {
    public StreamDisplay {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("display id must not be blank");
        if (backingBlock == null || backingBlock.getWorld() == null) throw new IllegalArgumentException("backing block must have a world");
        if (facing != BlockFace.NORTH && facing != BlockFace.SOUTH && facing != BlockFace.EAST && facing != BlockFace.WEST) {
            throw new IllegalArgumentException("display must face north, south, east, or west");
        }
        if (tilesX < 1 || tilesY < 1) throw new IllegalArgumentException("display dimensions must be positive");
        backingBlock = backingBlock.clone();
    }

    @Override
    public Location backingBlock() {
        return backingBlock.clone();
    }

    /** Tile index (row-major from the top-left) for a column and row counted from the bottom. */
    public static int tileIndex(final int column, final int rowFromBottom, final int tilesX, final int tilesY) {
        int rowFromTop = tilesY - 1 - rowFromBottom;
        return rowFromTop * tilesX + column;
    }

    /** Column (0-based from the display's left edge as seen from the front). */
    public int columnOf(final int tileIndex) {
        return tileIndex % tilesX;
    }

    /** Row counted from the bottom edge (0 = bottom row). */
    public int rowFromBottomOf(final int tileIndex) {
        return tilesY - 1 - (tileIndex / tilesX);
    }
}
