package net.angw.mmcp.agent;

import java.util.UUID;
import net.angw.mmcp.api.ErrorCode;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

/**
 * A body picking up a dropped item the way a player does: not before the pickup delay ends, not an item that belongs to
 * someone else, only what fits, and only if no plugin cancels {@link EntityPickupItemEvent} (WorldGuard's item-pickup
 * flag, CoreProtect's pickup log and similar listen to it). Main thread.
 */
final class Pickup {
    private Pickup() {}

    /**
     * @param taken  items moved into the body's inventory
     * @param reason why none were, when {@code taken} is 0
     * @param code   the error a tool reports for that reason
     */
    record Result(int taken, String reason, ErrorCode code) {
        static Result none(ErrorCode code, String reason) {
            return new Result(0, reason, code);
        }
    }

    static Result take(Player body, Item item) {
        if (!item.isValid()) return Result.none(ErrorCode.NOT_FOUND, "the item is gone");
        if (item.getPickupDelay() > 0) return Result.none(ErrorCode.BUSY, "it was just dropped and cannot be picked up yet (" + item.getPickupDelay() + " ticks)");
        UUID owner = item.getOwner();
        if (owner != null && !owner.equals(body.getUniqueId())) return Result.none(ErrorCode.FORBIDDEN, "it belongs to someone else");
        ItemStack stack = item.getItemStack();
        if (stack.isEmpty()) return Result.none(ErrorCode.NOT_FOUND, "the item is empty");
        PlayerInventory inv = body.getInventory();
        int fits = Math.min(stack.getAmount(), room(inv, stack));
        if (fits <= 0) return Result.none(ErrorCode.LIMIT_EXCEEDED, "the body's inventory is full");
        EntityPickupItemEvent ev = new EntityPickupItemEvent(body, item, stack.getAmount() - fits);
        if (!ev.callEvent()) return Result.none(ErrorCode.FORBIDDEN, "a plugin did not allow picking it up here");
        ItemStack part = stack.clone();
        part.setAmount(fits);
        int notFit = inv.addItem(part).values().stream().mapToInt(ItemStack::getAmount).sum();
        int taken = fits - notFit;
        if (taken <= 0) return Result.none(ErrorCode.LIMIT_EXCEEDED, "the body's inventory is full");
        body.playPickupItemAnimation(item, taken);
        int left = stack.getAmount() - taken;
        if (left <= 0) {
            item.remove();
        } else {
            stack.setAmount(left);
            item.setItemStack(stack);
        }
        return new Result(taken, null, null);
    }

    /** How many of {@code stack} the main inventory (hotbar and storage, not armor) can still take. */
    static int room(PlayerInventory inv, ItemStack stack) {
        int max = stack.getMaxStackSize();
        int room = 0;
        ItemStack[] slots = inv.getStorageContents();
        for (ItemStack s : slots) {
            if (s == null || s.isEmpty()) room += max;
            else if (s.isSimilar(stack)) room += Math.max(0, max - s.getAmount());
        }
        return room;
    }
}
