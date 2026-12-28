package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.QQBridgeMod;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

/**
 * 真隐身的事件钩子：
 * <ul>
 *   <li>别人开始"追踪"一个隐身玩家时取消掉 —— 客户端压根不会生成这个实体（没粒子的关键）</li>
 *   <li>每隔几帧把所有隐身玩家再从所有客户端抹一遍（防漏网）</li>
 *   <li>有玩家进服时，把隐身的人从他视野里抹掉</li>
 *   <li>玩家退出时清掉隐身标记</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = QQBridgeMod.MOD_ID)
public class VanishEvents {

    private static final Logger LOGGER = LogUtils.getLogger();
    /** 每 5 帧（0.25 秒）巡检一次 */
    private static int tickCounter = 0;

    @SubscribeEvent
    public static void onStartTracking(PlayerEvent.StartTracking event) {
        if (!(event.getTarget() instanceof ServerPlayer target)) {
            return;
        }
        if (event.getEntity() == target || !VanishService.isVanished(target)) {
            return;
        }
        event.setCanceled(true);
        if (event.getEntity() instanceof ServerPlayer viewer) {
            VanishService.hideFrom(viewer, target);
        }
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (++tickCounter % 5 != 0) {
            return;
        }
        try {
            VanishService.sweep(net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer());
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 隐身巡检失败: {}", e.toString());
        }
    }

    @SubscribeEvent
    public static void onLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer joiner)) {
            return;
        }
        try {
            for (ServerPlayer other : joiner.getServer().getPlayerList().getPlayers()) {
                if (other != joiner && VanishService.isVanished(other)) {
                    VanishService.hideFrom(joiner, other);
                }
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 新玩家进服时处理隐身失败: {}", e.toString());
        }
    }

    /** 隐身期间发言不广播（一说话就暴露了）。发言者自己客户端仍会显示自己那条。 */
    @SubscribeEvent
    public static void onChat(ServerChatEvent event) {
        if (VanishService.isVanished(event.getPlayer())) {
            event.setCanceled(true);
        }
    }
    @SubscribeEvent
    public static void onLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer p) {
            VanishService.forget(p.getUUID());
        }
    }
}
