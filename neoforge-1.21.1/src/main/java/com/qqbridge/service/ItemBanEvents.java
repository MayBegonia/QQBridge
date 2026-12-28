package com.qqbridge.service;

import com.qqbridge.QQBridgeMod;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 物品封禁的事件拦截（NeoForge 1.21.1）：
 * 合成后清除、拾取拦截、右键使用/放置拦截、破坏与攻击时手持禁用物品拦截、
 * 每 10 tick 扫描背包/护甲/副手并清除被封物品。
 */
@EventBusSubscriber(modid = QQBridgeMod.MOD_ID, bus = EventBusSubscriber.Bus.GAME)
public class ItemBanEvents {

    private static final Map<UUID, Long> LAST_MSG = new HashMap<>();

    private static ItemBanService svc() {
        ItemBanService s = ItemBanService.get();
        return (s != null && s.isEnabled()) ? s : null;
    }

    private static void warn(Player player, String itemId) {
        UUID id = player.getUUID();
        long now = System.currentTimeMillis();
        Long last = LAST_MSG.get(id);
        if (last != null && now - last < 3000L) {
            return;
        }
        LAST_MSG.put(id, now);
        player.sendSystemMessage(Component.literal("§c[服务器] 物品 " + itemId + " 已被禁用，无法使用/持有。"));
    }

    private static boolean bannedHand(Player player) {
        ItemBanService s = svc();
        if (s == null) {
            return false;
        }
        ItemStack main = player.getMainHandItem();
        if (s.isBanned(main)) {
            warn(player, ItemBanService.idOf(main));
            return true;
        }
        ItemStack off = player.getOffhandItem();
        if (s.isBanned(off)) {
            warn(player, ItemBanService.idOf(off));
            return true;
        }
        return false;
    }

    /** 每 10 tick 清理背包里出现的被封物品。 */
    @SubscribeEvent
    public static void onPlayerTick(PlayerTickEvent.Post event) {
        ItemBanService s = svc();
        if (s == null || !(event.getEntity() instanceof ServerPlayer sp)) {
            return;
        }
        if (sp.tickCount % 10 != 0) {
            return;
        }
        boolean removed = false;
        removed |= scan(s, sp, sp.getInventory().items);
        removed |= scan(s, sp, sp.getInventory().armor);
        removed |= scan(s, sp, sp.getInventory().offhand);
        if (removed) {
            sp.containerMenu.broadcastChanges();
        }
    }

    private static boolean scan(ItemBanService s, ServerPlayer sp, java.util.List<ItemStack> list) {
        boolean removed = false;
        for (ItemStack stack : list) {
            if (s.isBanned(stack)) {
                warn(sp, ItemBanService.idOf(stack));
                stack.setCount(0);
                removed = true;
            }
        }
        return removed;
    }

    @SubscribeEvent
    public static void onPickup(ItemEntityPickupEvent.Pre event) {
        ItemBanService s = svc();
        if (s == null) {
            return;
        }
        ItemStack stack = event.getItemEntity().getItem();
        if (s.isBanned(stack)) {
            warn(event.getPlayer(), ItemBanService.idOf(stack));
            event.setCanPickup(TriState.FALSE);
        }
    }

    @SubscribeEvent
    public static void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (bannedHand(event.getEntity())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (bannedHand(event.getEntity())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (bannedHand(event.getEntity())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (bannedHand(event.getEntity())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onBreak(BlockEvent.BreakEvent event) {
        if (event.getPlayer() != null && bannedHand(event.getPlayer())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onPlace(BlockEvent.EntityPlaceEvent event) {
        if (event.getEntity() instanceof Player p && bannedHand(p)) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onAttack(AttackEntityEvent event) {
        if (bannedHand(event.getEntity())) {
            event.setCanceled(true);
        }
    }

    /** 合成出来的禁用物品立刻清除。 */
    @SubscribeEvent
    public static void onCrafted(PlayerEvent.ItemCraftedEvent event) {
        ItemBanService s = svc();
        if (s == null || !(event.getEntity() instanceof ServerPlayer sp)) {
            return;
        }
        ItemStack crafted = event.getCrafting();
        if (s.isBanned(crafted)) {
            warn(sp, ItemBanService.idOf(crafted));
            for (ItemStack stack : sp.getInventory().items) {
                if (s.isBanned(stack)) {
                    stack.setCount(0);
                }
            }
            sp.containerMenu.broadcastChanges();
        }
    }
}
