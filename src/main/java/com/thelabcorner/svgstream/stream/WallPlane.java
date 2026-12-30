package com.thelabcorner.svgstream.stream;

import com.thelabcorner.svgstream.api.StreamDisplay;
import org.bukkit.Location;
import org.bukkit.block.BlockFace;

/**
 * Wall-plane geometry for eye-ray hit-testing (pure primitive math, no server calls).
 *
 * <p>Derived once from the persisted {@link StreamDisplay}: backing min-corner
 * {@code B}, facing {@code F} (toward the viewer). With {@code n = F.direction},
 * {@code r = (F.modZ, 0, -F.modX)} (columns increase along {@code r}, matching
 * frame placement), {@code u = +Y}, {@code C0 = B + (0.5, 0.5, 0.5)} and
 * {@code P0 = C0 + n * }{@link #FRAME_PLANE_OFFSET} (the bottom-left tile center,
 * on the item-frame plane). A point on the plane is {@code P0 + s*r + v*u} with
 * {@code s} in {@code [-0.5, tilesX-0.5]} and {@code v} in {@code [-0.5, tilesY-0.5]}.</p>
 *
 * <p>SVG pixel output: {@code px = (s + 0.5) * 128} from the left edge,
 * {@code pyTop = (tilesY - (v + 0.5)) * 128} from the top edge (y down, half-open
 * {@code [x0, x1)}), with a {@link #EPS_PX} rim tolerance clamped to the wall.</p>
 *
 * <p>{@link #intersect} is allocation-free: results are written into a caller-owned
 * {@link AimHit} out-parameter. The direction need not be pre-normalized (it is
 * rescaled defensively; {@code t} in the hit is then a true distance).</p>
 */
public record WallPlane(double p0x, double p0y, double p0z,
                        double nx, double ny, double nz,
                        double rx, double ry, double rz,
                        int tilesX, int tilesY) {

    /** Distance from backing-block centers to the frame plane (matches frame spawn offset). */
    public static final double FRAME_PLANE_OFFSET = 0.501;
    /** Minimum {@code -D·n} accepted (0.5 = 60 degrees off normal). */
    public static final double MIN_COS = 0.5;
    /** {@code D·n >= -EPS_PARALLEL} is rejected as parallel/behind-facing. */
    public static final double EPS_PARALLEL = 1e-3;
    /** Hits closer than this are rejected (eye essentially on the plane). */
    public static final double T_MIN = 0.1;
    /** Rim tolerance in pixels, clamped to the wall edge. */
    public static final double EPS_PX = 0.5;

    public WallPlane {
        if (tilesX < 1 || tilesY < 1) throw new IllegalArgumentException("wall dimensions must be positive");
    }

    /**
     * Builds the plane for a placed display, or {@code null} when {@code display}
     * is {@code null} (fillFrames-only walls have no hit-testing).
     */
    public static WallPlane fromDisplay(final StreamDisplay display) {
        if (display == null) {
            return null;
        }
        Location b = display.backingBlock();
        BlockFace f = display.facing();
        double fx = f.getModX();
        double fy = f.getModY();
        double fz = f.getModZ();
        double ox = b.getX() + 0.5 + fx * FRAME_PLANE_OFFSET;
        double oy = b.getY() + 0.5 + fy * FRAME_PLANE_OFFSET;
        double oz = b.getZ() + 0.5 + fz * FRAME_PLANE_OFFSET;
        return new WallPlane(ox, oy, oz, fx, fy, fz, f.getModZ(), 0.0, -f.getModX(),
                display.tilesX(), display.tilesY());
    }

    public int widthPx() {
        return tilesX * 128;
    }

    public int heightPx() {
        return tilesY * 128;
    }

    /** Instance convenience for {@link #intersect(WallPlane, double, double, double, double, double, double, double, AimHit)}. */
    public boolean intersect(final double ex, final double ey, final double ez,
                             final double dx, final double dy, final double dz,
                             final double maxDist, final AimHit out) {
        return intersect(this, ex, ey, ez, dx, dy, dz, maxDist, out);
    }

    /**
     * Intersects the eye ray {@code E + t*D} with {@code plane}. On a miss
     * {@code out} is reset ({@code hit == false}, {@code tileIndex == -1}).
     *
     * @return true when the (clamped) hit lies on the wall within {@code maxDist}
     */
    public static boolean intersect(final WallPlane plane,
                                    final double ex, final double ey, final double ez,
                                    final double dx, final double dy, final double dz,
                                    final double maxDist, final AimHit out) {
        if (out == null) {
            return false;
        }
        if (plane == null || Double.isNaN(maxDist)) {
            out.miss();
            return false;
        }
        double len2 = dx * dx + dy * dy + dz * dz;
        if (!(len2 > 0.0)) { // zero or NaN direction
            out.miss();
            return false;
        }
        double inv = 1.0 / Math.sqrt(len2);
        double ndx = dx * inv;
        double ndy = dy * inv;
        double ndz = dz * inv;
        double denom = ndx * plane.nx + ndy * plane.ny + ndz * plane.nz;
        if (denom >= -EPS_PARALLEL) { // parallel to the plane or facing away
            out.miss();
            return false;
        }
        if (-denom < MIN_COS) { // beyond 60 degrees off normal
            out.miss();
            return false;
        }
        double t = ((plane.p0x - ex) * plane.nx + (plane.p0y - ey) * plane.ny + (plane.p0z - ez) * plane.nz) / denom;
        if (!(t >= T_MIN) || t > maxDist) { // behind the eye, too close, too far, or NaN
            out.miss();
            return false;
        }
        double hx = ex + ndx * t;
        double hy = ey + ndy * t;
        double hz = ez + ndz * t;
        double relx = hx - plane.p0x;
        double rely = hy - plane.p0y;
        double relz = hz - plane.p0z;
        double s = relx * plane.rx + rely * plane.ry + relz * plane.rz;
        double v = rely; // u = +Y
        double wpx = plane.widthPx();
        double hpx = plane.heightPx();
        double px = (s + 0.5) * 128.0;
        double pyTop = (plane.tilesY - (v + 0.5)) * 128.0;
        if (px < -EPS_PX || px > wpx + EPS_PX || pyTop < -EPS_PX || pyTop > hpx + EPS_PX) {
            out.miss();
            return false;
        }
        double cpx = Math.max(0.0, Math.min(px, wpx));
        double cpy = Math.max(0.0, Math.min(pyTop, hpx));
        int col = (int) (cpx / 128.0);
        if (col >= plane.tilesX) col = plane.tilesX - 1; // rim px == widthPx
        int rowFromTop = (int) (cpy / 128.0);
        if (rowFromTop >= plane.tilesY) rowFromTop = plane.tilesY - 1;
        out.hit = true;
        out.t = t;
        out.px = cpx;
        out.pyTop = cpy;
        out.tileIndex = rowFromTop * plane.tilesX + col;
        out.col = col;
        out.rowFromTop = rowFromTop;
        return true;
    }

    /** Mutable intersect result holder (reused across flushes; no allocation in hot paths). */
    public static final class AimHit {
        public boolean hit;
        public double t;
        public double px;
        public double pyTop;
        public int tileIndex = -1;
        public int col = -1;
        public int rowFromTop = -1;

        public void miss() {
            hit = false;
            t = 0.0;
            px = 0.0;
            pyTop = 0.0;
            tileIndex = -1;
            col = -1;
            rowFromTop = -1;
        }
    }
}
