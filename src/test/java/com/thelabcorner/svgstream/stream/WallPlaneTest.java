package com.thelabcorner.svgstream.stream;

import com.thelabcorner.svgstream.api.StreamDisplay;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Geometry contract: center hits from all four facings (N-wall mirror),
 * corners, oblique/parallel/behind/miss rejections, rim clamp, half-open
 * tile boundaries, negative coordinates. Wall is 4x2 tiles on backing
 * block (0, 64, 0); frame plane offset 0.501.
 */
class WallPlaneTest {

    private static WallPlane plane(final BlockFace facing) {
        StreamDisplay d = new StreamDisplay("t", new Location(mockWorld(), 0, 64, 0), facing, 4, 2);
        return WallPlane.fromDisplay(d);
    }

    @Test
    void southCenterHit() {
        WallPlane plane = plane(BlockFace.SOUTH); // n=+Z, r=+X, P0=(0.5,64.5,1.001)
        WallPlane.AimHit hit = new WallPlane.AimHit();
        assertTrue(plane.intersect(2.0, 65.0, 5.0, 0, 0, -1, 6.0, hit));
        assertTrue(hit.hit);
        assertEquals(3.999, hit.t, 1e-6);
        assertEquals(256.0, hit.px, 1e-9);
        assertEquals(128.0, hit.pyTop, 1e-9);
        assertEquals(2, hit.col);
        assertEquals(1, hit.rowFromTop);
        assertEquals(6, hit.tileIndex);
    }

    @Test
    void northCenterHitMirror() {
        // Facing NORTH: viewer stands north of the wall looking south; columns
        // increase toward -X (viewer's right). Image px=256 therefore needs
        // world x=-1.0, mirrored versus the SOUTH case (x=+2.0).
        WallPlane plane = plane(BlockFace.NORTH); // n=-Z, r=-X, P0=(0.5,64.5,-0.001) [C0 z=0.5, +n*0.501]
        WallPlane.AimHit hit = new WallPlane.AimHit();
        assertTrue(plane.intersect(-1.0, 65.0, -5.0, 0, 0, 1, 6.0, hit));
        assertEquals(4.999, hit.t, 1e-6);
        assertEquals(256.0, hit.px, 1e-9);
        assertEquals(128.0, hit.pyTop, 1e-9);
        assertEquals(6, hit.tileIndex);
        // The SOUTH-side world point must miss here (mirrored wall spans x in [-3,1]).
        assertFalse(plane.intersect(2.0, 65.0, -5.0, 0, 0, 1, 6.0, hit));
    }

    @Test
    void eastCenterHit() {
        WallPlane plane = plane(BlockFace.EAST); // n=+X, r=-Z, P0=(1.001,64.5,0.5)
        WallPlane.AimHit hit = new WallPlane.AimHit();
        assertTrue(plane.intersect(5.0, 65.0, -1.0, -1, 0, 0, 6.0, hit));
        assertEquals(3.999, hit.t, 1e-6);
        assertEquals(256.0, hit.px, 1e-9);
        assertEquals(6, hit.tileIndex);
    }

    @Test
    void westCenterHit() {
        WallPlane plane = plane(BlockFace.WEST); // n=-X, r=+Z, P0=(-0.001,64.5,0.5) [C0 x=0.5, +n*0.501]
        WallPlane.AimHit hit = new WallPlane.AimHit();
        assertTrue(plane.intersect(-5.0, 65.0, 2.0, 1, 0, 0, 6.0, hit));
        assertEquals(4.999, hit.t, 1e-6);
        assertEquals(256.0, hit.px, 1e-9);
        assertEquals(6, hit.tileIndex);
    }

    @Test
    void cornerTileCenters() {
        WallPlane plane = plane(BlockFace.SOUTH);
        WallPlane.AimHit hit = new WallPlane.AimHit();
        // Bottom-left tile center (P0 itself): px=64, pyTop=192, tile 4 (row-from-top 1, col 0).
        assertTrue(plane.intersect(0.5, 64.5, 5.0, 0, 0, -1, 6.0, hit));
        assertEquals(64.0, hit.px, 1e-9);
        assertEquals(192.0, hit.pyTop, 1e-9);
        assertEquals(4, hit.tileIndex);
        // Top-left tile center: pyTop=64, tile 0.
        assertTrue(plane.intersect(0.5, 65.5, 5.0, 0, 0, -1, 6.0, hit));
        assertEquals(64.0, hit.pyTop, 1e-9);
        assertEquals(0, hit.tileIndex);
    }

    @Test
    void obliqueRejection() {
        // 61 degrees off normal: -D·n = cos(61°) ≈ 0.485 < MIN_COS 0.5 -> reject.
        // 59 degrees: cos ≈ 0.515 -> accept, aimed at the wall center by construction.
        WallPlane plane = plane(BlockFace.SOUTH);
        WallPlane.AimHit hit = new WallPlane.AimHit();
        double cx = 2.0, cy = 65.0, cz = 1.001;
        double r61 = Math.toRadians(61);
        double dx61 = Math.sin(r61), dz61 = -Math.cos(r61);
        assertFalse(plane.intersect(cx - dx61 * 4, cy, cz - dz61 * 4, dx61, 0, dz61, 6.0, hit));
        assertFalse(hit.hit);
        double r59 = Math.toRadians(59);
        double dx59 = Math.sin(r59), dz59 = -Math.cos(r59);
        assertTrue(plane.intersect(cx - dx59 * 4, cy, cz - dz59 * 4, dx59, 0, dz59, 6.0, hit));
        assertEquals(256.0, hit.px, 1e-6);
        assertEquals(6, hit.tileIndex);
    }

    @Test
    void parallelBehindAndTooCloseRejected() {
        WallPlane plane = plane(BlockFace.SOUTH);
        WallPlane.AimHit hit = new WallPlane.AimHit();
        // Parallel to the plane.
        assertFalse(plane.intersect(2.0, 65.0, 5.0, 1, 0, 0, 6.0, hit));
        // Looking away from the wall (denom > 0).
        assertFalse(plane.intersect(2.0, 65.0, 5.0, 0, 0, 1, 6.0, hit));
        // Eye behind the plane looking through it (t < 0).
        assertFalse(plane.intersect(0.5, 64.5, 0.0, 0, 0, -1, 6.0, hit));
        // Eye closer than T_MIN to the plane.
        assertFalse(plane.intersect(0.5, 64.5, 1.05, 0, 0, -1, 6.0, hit));
        // Beyond maxDist.
        assertFalse(plane.intersect(2.0, 65.0, 5.0, 0, 0, -1, 1.0, hit));
        assertFalse(hit.hit);
        assertEquals(-1, hit.tileIndex);
    }

    @Test
    void offWallMiss() {
        WallPlane plane = plane(BlockFace.SOUTH);
        WallPlane.AimHit hit = new WallPlane.AimHit();
        assertFalse(plane.intersect(10.0, 65.0, 5.0, 0, 0, -1, 6.0, hit)); // px=1280, beyond 512+0.5
        assertFalse(plane.intersect(2.0, 80.0, 5.0, 0, 0, -1, 6.0, hit));  // above the wall
    }

    @Test
    void rimClampAndBoundaries() {
        WallPlane plane = plane(BlockFace.SOUTH);
        WallPlane.AimHit hit = new WallPlane.AimHit();
        // Right rim: px == widthPx (512) clamps to the last column.
        assertTrue(plane.intersect(4.0, 65.0, 5.0, 0, 0, -1, 6.0, hit));
        assertEquals(512.0, hit.px, 1e-9);
        assertEquals(3, hit.col);
        assertEquals(7, hit.tileIndex);
        // Half-open boundary: px == 128 lands in column 1, not column 0.
        assertTrue(plane.intersect(1.0, 65.0, 5.0, 0, 0, -1, 6.0, hit));
        assertEquals(128.0, hit.px, 1e-9);
        assertEquals(1, hit.col);
        assertEquals(5, hit.tileIndex);
    }

    @Test
    void negativeCoordinates() {
        WallPlane plane = plane(BlockFace.SOUTH);
        WallPlane.AimHit hit = new WallPlane.AimHit();
        // px = -0.3 (within the 0.5px rim): hit, clamped to 0 / column 0.
        assertTrue(plane.intersect(-0.00234375, 65.0, 5.0, 0, 0, -1, 6.0, hit));
        assertEquals(0.0, hit.px, 1e-9);
        assertEquals(0, hit.col);
        assertEquals(4, hit.tileIndex);
        // px = -1 (beyond the rim): miss.
        assertFalse(plane.intersect(-0.5078125, 65.0, 5.0, 0, 0, -1, 6.0, hit));
    }

    @Test
    void intersectPerfSanity() {
        WallPlane plane = plane(BlockFace.SOUTH);
        WallPlane.AimHit hit = new WallPlane.AimHit();
        int n = 200_000;
        long hits = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            if (WallPlane.intersect(plane, 2.0, 65.0, 5.0, 0, 0, -1, 6.0, hit)) {
                hits++;
            }
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("PERF wallplane intersect: %d in %d ms%n", n, ms);
        assertEquals(n, hits);
        assertTrue(ms < 5000, "200k intersects took " + ms + "ms (loose bound; expected well under 1s)");
    }

    private static World mockWorld() {
        return (World) java.lang.reflect.Proxy.newProxyInstance(
                WallPlaneTest.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getName")) return "world";
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == long.class) return 0L;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                });
    }
}
