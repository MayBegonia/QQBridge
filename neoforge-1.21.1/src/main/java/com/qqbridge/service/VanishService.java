package com.qqbridge.service;

import com.mojang.datafixers.util.Pair;
import com.mojang.logging.LogUtils;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 真隐身（vanish）。
 * <p>
 * 和原版隐身药水的区别：药水只是不渲染模型，<b>装备和手持物品照样看得见</b>，还会冒白色粒子
 * （[Minecraft Wiki: Invisibility](https://minecraft.wiki/w/Invisibility) 明确写了 "has no effect on
 * held items, worn armor"）。
 * <p>
 * 这里的做法更彻底：直接让其他玩家的客户端里<b>压根没有这个实体</b> ——
 * 不发实体生成包、已在看着的发移除包，再从 TAB 列表里摘掉。
 * 于是模型、装备、手持、名字牌、粒子全都没有，只剩"这个人不存在"。
 * <p>
 * 代价是"解除隐身"要手动把实体补发回去，代码里 {@link #showTo} 做的就是这个；
 * 万一哪个客户端没补上，<b>重新进一次服务器</b>必定恢复正常（进服时所有数据都会重发）。
 */
public class VanishService {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 当前处于隐身状态的玩家 UUID */
    private static final Set<UUID> VANISHED = ConcurrentHashMap.newKeySet();

    public static boolean isVanished(ServerPlayer player) {
        return player != null && VANISHED.contains(player.getUUID());
    }

    /** 切换隐身状态；返回 true 表示"现在处于隐身中"。 */
    public static boolean toggle(ServerPlayer player) {
        if (isVanished(player)) {
            unvanish(player);
            return false;
        }
        vanish(player);
        return true;
    }

    public static void vanish(ServerPlayer player) {
        if (player == null || !VANISHED.add(player.getUUID())) {
            return;
        }
        MinecraftServer server = player.getServer();
        if (server != null) {
            for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                hideFrom(other, player);
            }
        }
        LOGGER.info("[QQBridge] {} 进入隐身（其他玩家客户端里不再有这个实体）", player.getGameProfile().getName());
    }

    public static void unvanish(ServerPlayer player) {
        if (player == null || !VANISHED.remove(player.getUUID())) {
            return;
        }
        MinecraftServer server = player.getServer();
        if (server != null) {
            for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                showTo(other, player);
            }
        }
        LOGGER.info("[QQBridge] {} 解除隐身", player.getGameProfile().getName());
    }

    /** 玩家退出时清掉标记：他重新进服时本来就是从零开始，不该还挂着隐身。 */
    public static void forget(UUID uuid) {
        if (uuid != null && VANISHED.remove(uuid)) {
            LOGGER.info("[QQBridge] 玩家 {} 退出，已清除隐身标记", uuid);
        }
    }

    /**
     * 巡检：把所有隐身玩家再从所有客户端里抹一遍。
     * <p>
     * 光靠"取消追踪"不够保险 —— 一旦有人新走进视野范围，服务器会重新发一次实体生成包。
     * 所以每隔几帧重发一次移除包，保证客户端上永远不会留下这个实体。
     */
    public static void sweep(MinecraftServer server) {
        if (VANISHED.isEmpty() || server == null) {
            return;
        }
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        for (ServerPlayer target : players) {
            if (!VANISHED.contains(target.getUUID())) {
                continue;
            }
            for (ServerPlayer viewer : players) {
                if (viewer != target) {
                    hideFrom(viewer, target);
                }
            }
        }
    }

    /** 把某个隐身玩家从某个客户端的视野里抹掉。 */
    public static void hideFrom(ServerPlayer viewer, ServerPlayer target) {
        if (viewer == null || target == null || viewer == target) {
            return;
        }
        try {
            viewer.connection.send(new ClientboundRemoveEntitiesPacket(target.getId()));
            viewer.connection.send(new ClientboundPlayerInfoRemovePacket(List.of(target.getUUID())));
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 隐藏玩家失败: {}", e.toString());
        }
    }

    /** 把某个玩家重新推回某个客户端的视野（TAB 条目 + 实体 + 装备）。 */
    public static void showTo(ServerPlayer viewer, ServerPlayer target) {
        if (viewer == null || target == null || viewer == target) {
            return;
        }
        try {
            // 顺序要紧：先补 TAB/玩家信息，客户端才有档案来生成玩家实体
            viewer.connection.send(new ClientboundPlayerInfoUpdatePacket(
                    ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER, target));
            // 1.21.1 起没有 ClientboundAddPlayerPacket 了，玩家实体也走通用的 AddEntity
            viewer.connection.send(new ClientboundAddEntityPacket(
                    target.getId(), target.getUUID(), target.getX(), target.getY(), target.getZ(),
                    target.getXRot(), target.getYRot(), EntityType.PLAYER, 0,
                    target.getDeltaMovement(), target.getYHeadRot()));
            List<Pair<EquipmentSlot, ItemStack>> equipment = equipmentOf(target);
            if (!equipment.isEmpty()) {
                viewer.connection.send(new ClientboundSetEquipmentPacket(target.getId(), equipment));
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 恢复玩家显示失败: {}", e.toString());
        }
    }

    /** 把玩家身上所有非空装备槽打包（手里拿的、身上穿的都算）。 */
    private static List<Pair<EquipmentSlot, ItemStack>> equipmentOf(ServerPlayer player) {
        List<Pair<EquipmentSlot, ItemStack>> list = new ArrayList<>();
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            ItemStack stack = player.getItemBySlot(slot);
            if (!stack.isEmpty()) {
                list.add(Pair.of(slot, stack.copy()));
            }
        }
        return list;
    }
}
