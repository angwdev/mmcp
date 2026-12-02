package net.angw.mmcp.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Relative directions for perception output. Minecraft yaw: 0 = south (+Z), 90 = west (-X),
 * 180 = north (-Z), 270/-90 = east (+X).
 */
public final class Directions {
    private static final String[] RELATIVE = {
            "ahead", "ahead-right", "right", "behind-right", "behind", "behind-left", "left", "ahead-left"};
    private static final String[] COMPASS = {"south", "southwest", "west", "northwest", "north", "northeast", "east", "southeast"};

    private Directions() {}

    /** Yaw (degrees) an observer must face to look along (dx, dz). */
    public static double yawTowards(double dx, double dz) {
        return normalize(Math.toDegrees(Math.atan2(-dx, dz)));
    }

    public static double normalize(double yaw) {
        double y = yaw % 360.0;
        if (y < 0) y += 360.0;
        return y;
    }

    /** Signed angle (-180, 180] from the observer's facing to the target; positive = to the right. */
    public static double bearing(double observerYaw, double dx, double dz) {
        double d = yawTowards(dx, dz) - normalize(observerYaw);
        while (d > 180) d -= 360;
        while (d <= -180) d += 360;
        // Yaw grows clockwise seen from above (south -> west), i.e. towards the observer's right.
        return d;
    }

    public static String relative(double observerYaw, double dx, double dz) {
        if (Math.abs(dx) < 1e-6 && Math.abs(dz) < 1e-6) return "here";
        double b = bearing(observerYaw, dx, dz);
        int idx = (int) Math.floor(((b + 360 + 22.5) % 360) / 45.0);
        return RELATIVE[idx];
    }

    public static String compass(double dx, double dz) {
        if (Math.abs(dx) < 1e-6 && Math.abs(dz) < 1e-6) return "here";
        int idx = (int) Math.floor(((yawTowards(dx, dz) + 22.5) % 360) / 45.0);
        return COMPASS[idx];
    }

    /** {dist, dir (relative to facing), compass, dy} for an observer at (ox,oy,oz) facing yaw. */
    public static Map<String, Object> describe(double ox, double oy, double oz, double yaw, double tx, double ty, double tz) {
        double dx = tx - ox, dy = ty - oy, dz = tz - oz;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dist", Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz) * 10) / 10.0);
        boolean vertical = Math.abs(dx) < 0.5 && Math.abs(dz) < 0.5;
        m.put("dir", vertical && Math.abs(dy) >= 0.5 ? (dy > 0 ? "above" : "below") : relative(yaw, dx, dz));
        m.put("compass", vertical ? "here" : compass(dx, dz));
        m.put("dy", Math.round(dy * 10) / 10.0);
        return m;
    }
}
