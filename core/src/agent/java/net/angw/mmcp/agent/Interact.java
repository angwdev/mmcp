package net.angw.mmcp.agent;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;

/**
 * Vanilla interaction for bodies through ServerPlayerGameMode, by reflection on Paper's
 * Mojang-mapped runtime (spike S7: no paperweight-userdev). Names are Mojang names.
 * {@link #probe()} resolves everything up front so a Paper change fails the module at load.
 */
final class Interact {
    private Interact() {}

    /** Resolves every class and method used; throws if Paper's internals changed. */
    static void probe() throws ReflectiveOperationException {
        Class<?> gm = c("net.minecraft.server.level.ServerPlayerGameMode");
        gm.getMethod("useItemOn", c("net.minecraft.server.level.ServerPlayer"), c("net.minecraft.world.level.Level"),
                c("net.minecraft.world.item.ItemStack"), c("net.minecraft.world.InteractionHand"), c("net.minecraft.world.phys.BlockHitResult"));
        gm.getMethod("useItem", c("net.minecraft.server.level.ServerPlayer"), c("net.minecraft.world.level.Level"),
                c("net.minecraft.world.item.ItemStack"), c("net.minecraft.world.InteractionHand"));
        c("net.minecraft.world.phys.BlockHitResult").getConstructor(c("net.minecraft.world.phys.Vec3"),
                c("net.minecraft.core.Direction"), c("net.minecraft.core.BlockPos"), boolean.class);
        c("net.minecraft.world.InteractionHand").getField("MAIN_HAND");
        c("net.minecraft.world.entity.player.Player").getMethod("interactOn", c("net.minecraft.world.entity.Entity"),
                c("net.minecraft.world.InteractionHand"), c("net.minecraft.world.phys.Vec3"));
    }

    /** "Success[...]" / "Pass[]" / "Fail[]" → true when the interaction consumed the click. */
    static boolean succeeded(String result) {
        return result != null && (result.startsWith("Success") || result.startsWith("Consume"));
    }

    private static ClassLoader cl() {
        return Bukkit.getServer().getClass().getClassLoader();
    }

    private static Class<?> c(String name) throws ClassNotFoundException {
        return Class.forName(name, true, cl());
    }

    static Object handle(Player p) throws ReflectiveOperationException {
        return p.getClass().getMethod("getHandle").invoke(p);
    }

    static Object gameMode(Object serverPlayer) throws ReflectiveOperationException {
        Class<?> k = serverPlayer.getClass();
        while (k != null) {
            for (Field f : k.getDeclaredFields()) {
                if (f.getName().equals("gameMode")) {
                    f.setAccessible(true);
                    return f.get(serverPlayer);
                }
            }
            k = k.getSuperclass();
        }
        throw new NoSuchFieldException("gameMode");
    }

    static Object mainHand() throws ReflectiveOperationException {
        Class<?> hand = c("net.minecraft.world.InteractionHand");
        return hand.getField("MAIN_HAND").get(null);
    }

    static Object level(Object serverPlayer) throws ReflectiveOperationException {
        Method m = findNoArg(serverPlayer.getClass(), "level");
        return m.invoke(serverPlayer);
    }

    static Object itemInHand(Object serverPlayer) throws ReflectiveOperationException {
        Method m = serverPlayer.getClass().getMethod("getItemInHand", c("net.minecraft.world.InteractionHand"));
        return m.invoke(serverPlayer, mainHand());
    }

    static Object blockHit(Block b, BlockFace face) throws ReflectiveOperationException {
        Class<?> vec3 = c("net.minecraft.world.phys.Vec3");
        Class<?> dir = c("net.minecraft.core.Direction");
        Class<?> pos = c("net.minecraft.core.BlockPos");
        Class<?> hit = c("net.minecraft.world.phys.BlockHitResult");
        Object v = vec3.getConstructor(double.class, double.class, double.class)
                .newInstance(b.getX() + 0.5 + face.getModX() * 0.5, b.getY() + 0.5 + face.getModY() * 0.5,
                        b.getZ() + 0.5 + face.getModZ() * 0.5);
        Object d = dir.getField(face.name()).get(null);
        Object p = pos.getConstructor(int.class, int.class, int.class).newInstance(b.getX(), b.getY(), b.getZ());
        Constructor<?> ctor = hit.getConstructor(vec3, dir, pos, boolean.class);
        return ctor.newInstance(v, d, p, false);
    }

    /** ServerPlayerGameMode.useItemOn(ServerPlayer, Level, ItemStack, InteractionHand, BlockHitResult). */
    static String useItemOn(Player player, Block clicked, BlockFace face) throws ReflectiveOperationException {
        Object sp = handle(player);
        Object gm = gameMode(sp);
        Method m = gm.getClass().getMethod("useItemOn", c("net.minecraft.server.level.ServerPlayer"),
                c("net.minecraft.world.level.Level"), c("net.minecraft.world.item.ItemStack"),
                c("net.minecraft.world.InteractionHand"), c("net.minecraft.world.phys.BlockHitResult"));
        Object r = m.invoke(gm, sp, level(sp), itemInHand(sp), mainHand(), blockHit(clicked, face));
        return String.valueOf(r);
    }

    /** ServerPlayerGameMode.useItem(ServerPlayer, Level, ItemStack, InteractionHand) — buckets, food. */
    static String useItem(Player player) throws ReflectiveOperationException {
        Object sp = handle(player);
        Object gm = gameMode(sp);
        Method m = gm.getClass().getMethod("useItem", c("net.minecraft.server.level.ServerPlayer"),
                c("net.minecraft.world.level.Level"), c("net.minecraft.world.item.ItemStack"),
                c("net.minecraft.world.InteractionHand"));
        Object r = m.invoke(gm, sp, level(sp), itemInHand(sp), mainHand());
        return String.valueOf(r);
    }

    /**
     * Player.interactOn(Entity, InteractionHand, Vec3): right-click an entity with the held item, as the
     * vanilla interact packet does (feed, breed, leash, shear, milk, name tag, tame, ride). The click point
     * is relative to the entity: the middle of its body.
     */
    static String useOn(Player player, org.bukkit.entity.Entity target) throws ReflectiveOperationException {
        Object sp = handle(player);
        Object te = target.getClass().getMethod("getHandle").invoke(target);
        Class<?> vec3 = c("net.minecraft.world.phys.Vec3");
        Method m = c("net.minecraft.world.entity.player.Player").getMethod("interactOn", c("net.minecraft.world.entity.Entity"),
                c("net.minecraft.world.InteractionHand"), vec3);
        Object at = vec3.getConstructor(double.class, double.class, double.class).newInstance(0.0, target.getHeight() / 2, 0.0);
        return String.valueOf(m.invoke(sp, te, mainHand(), at));
    }

    private static Method findNoArg(Class<?> k, String name) throws NoSuchMethodException {
        for (Class<?> x = k; x != null; x = x.getSuperclass()) {
            for (Method m : x.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        throw new NoSuchMethodException(name);
    }
}
