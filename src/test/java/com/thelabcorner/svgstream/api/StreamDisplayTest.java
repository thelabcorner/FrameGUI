package com.thelabcorner.svgstream.api;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StreamDisplayTest {

    @Test
    void tileIndexMath() {
        // 4x3: bottom-left (col0,rowFromBottom0) is image tile 8 (row-major from top).
        assertEquals(8, StreamDisplay.tileIndex(0, 0, 4, 3));
        assertEquals(0, StreamDisplay.tileIndex(0, 2, 4, 3));
        assertEquals(11, StreamDisplay.tileIndex(3, 0, 4, 3));
        StreamDisplay d = new StreamDisplay("crash:wall",
                new Location(mockWorld(), 100, 101, 99), BlockFace.SOUTH, 4, 3);
        assertEquals(2, d.columnOf(10));
        assertEquals(0, d.rowFromBottomOf(10)); // tile 10 = bottom row, col 2
        assertEquals(2, d.rowFromBottomOf(2));  // tile 2 = top row
    }

    @Test
    void validation() {
        assertThrows(IllegalArgumentException.class,
                () -> new StreamDisplay("x", new Location(mockWorld(), 0, 0, 0), BlockFace.UP, 4, 3));
        assertThrows(IllegalArgumentException.class,
                () -> new StreamDisplay("x", new Location(mockWorld(), 0, 0, 0), BlockFace.SOUTH, 0, 3));
    }

    private static World mockWorld() {
        // Minimal proxy: only non-null identity is used by validation/clone.
        return (World) java.lang.reflect.Proxy.newProxyInstance(
                StreamDisplayTest.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getName")) return "world";
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == long.class) return 0L;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                });
    }
}
