package net.angw.mmcp.agent;

import net.citizensnpcs.util.NMS;
import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;

/**
 * Aiming a body's head at something. Citizens' {@code NPC.faceLocation} measures the angle from the entity's feet, so a
 * player-form body looking at a player's eyes 3 blocks away tilts its head about 25 degrees up. This measures from the
 * body's eyes, as a player aims. Main thread.
 */
final class Look {
    private Look() {}

    static void at(Body b, Location target) {
        LivingEntity e = b.living();
        if (e == null || target == null || target.getWorld() != e.getWorld()) return;
        Location eye = e.getEyeLocation();
        double dx = target.getX() - eye.getX(), dy = target.getY() - eye.getY(), dz = target.getZ() - eye.getZ();
        double flat = Math.hypot(dx, dz);
        if (flat < 1e-6 && Math.abs(dy) < 1e-6) return;
        float yaw = flat < 1e-6 ? eye.getYaw() : (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.clamp(-Math.toDegrees(Math.atan2(dy, flat)), -90, 90);
        NMS.look(e, yaw, pitch);
    }
}
