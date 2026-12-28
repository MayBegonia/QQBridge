package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.QQBridgeMod;
import com.qqbridge.config.ModConfig;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 新区块生成检测：抓"RTP / 跑新图"这种真正会拖慢服务器的行为。
 * <p>
 * 用 {@link ChunkEvent.Load#isNewChunk()} 精确判断"这个区块是不是刚从磁盘/生成器出来"，
 * 再按附近的玩家归因，统计时间窗口内的生成数量；
 * 超过阈值就播报"某人正在大量生成新区块"。
 * <p>
 * 好处：/home、/tpa 落到**已探索区域**不会产生新区块，因此不会误报。
 */
@EventBusSubscriber(modid = QQBridgeMod.MOD_ID, bus = EventBusSubscriber.Bus.GAME)
public final class ChunkWatch {

    private static final Logger LOGGER = LogUtils.getLogger();
    /** 归因半径（方块）：区块中心这个距离内最近的玩家算"是谁触发的" */
    private static final double ATTRIBUTE_RADIUS = 256.0;

    private static final Map<UUID, Deque<Long>> COUNTS = new HashMap<>();
    private static final Map<UUID, Long> LAST_ALERT = new HashMap<>();

    private ChunkWatch() {
    }

    @SubscribeEvent
    public static void onChunkLoad(ChunkEvent.Load event) {
        try {
            if (!event.isNewChunk()) {
                return;
            }
            if (!(event.getLevel() instanceof ServerLevel level)) {
                return;
            }
            QQBridgeMod mod = QQBridgeMod.instance();
            if (mod == null) {
                return;
            }
            ModConfig cfg = mod.config();
            if (cfg == null || !cfg.chunkWatchEnabled) {
                return;
            }

            ChunkPos pos = event.getChunk().getPos();
            double cx = (pos.x << 4) + 8.0;
            double cz = (pos.z << 4) + 8.0;

            ServerPlayer nearest = null;
            double best = ATTRIBUTE_RADIUS * ATTRIBUTE_RADIUS;
            for (ServerPlayer p : level.players()) {
                double dx = p.getX() - cx;
                double dz = p.getZ() - cz;
                double d2 = dx * dx + dz * dz;
                if (d2 < best) {
                    best = d2;
                    nearest = p;
                }
            }
            if (nearest == null) {
                return;
            }

            long now = System.currentTimeMillis();
            long windowMs = Math.max(1, cfg.chunkWatchWindowSeconds) * 1000L;
            UUID id = nearest.getUUID();
            Deque<Long> q = COUNTS.computeIfAbsent(id, k -> new ArrayDeque<>());
            q.addLast(now);
            while (!q.isEmpty() && now - q.peekFirst() > windowMs) {
                q.removeFirst();
            }

            if (q.size() < cfg.chunkWatchWarnChunks) {
                return;
            }
            Long last = LAST_ALERT.get(id);
            if (last != null && now - last < cfg.chunkWatchCooldownSeconds * 1000L) {
                return;
            }
            LAST_ALERT.put(id, now);

            int count = q.size();
            String type = "新区块";
            String chat = "§e[检测] §f" + nearest.getGameProfile().getName()
                    + " §e正在生成新区块：§c" + count + " 块/" + cfg.chunkWatchWindowSeconds + "秒"
                    + " §7（疑似 RTP 或跑新图）";
            LOGGER.warn("[QQBridge] {}", MovementWatch.stripColors(chat));

            MovementWatch.addExternalRecord(nearest, type, count, level.dimension().location().toString());

            try {
                if (cfg.chunkWatchBroadcast) {
                    nearest.getServer().getPlayerList().broadcastSystemMessage(
                            net.minecraft.network.chat.Component.literal(chat), false);
                }
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 区块播报失败: {}", e.toString());
            }

            // 不清空：冷却结束后如果还在跑图，会显示真实累计数量

        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 新区块检测异常: {}", e.toString());
        }
    }

    /** 玩家退出时清理统计。 */
    public static void forget(UUID id) {
        COUNTS.remove(id);
        LAST_ALERT.remove(id);
    }
}
