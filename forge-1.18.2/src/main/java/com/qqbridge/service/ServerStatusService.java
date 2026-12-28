package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 服务器信息查询：{@code /状态}。
 * <p>
 * 输出做成"卡片"样式（横线分隔 + emoji），并列出所有在线玩家名。
 * 隐身玩家（{@link VanishService}）既不计入在线数、也不出现在列表里 —— 否则隐身就白隐了。
 */
public class ServerStatusService {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final String LINE = "━━━━━━━━━━━━━━━━━━";

    private final MinecraftServer server;
    private final ModConfig config;

    public ServerStatusService(MinecraftServer server, ModConfig config) {
        this.server = server;
        this.config = config;
    }

    /** 状态报告（在线人数 / 玩家列表 / 白名单 / 运行时间 / 内存）。 */
    public void reportStatus(Consumer<String> reply) {
        // 主线程卡死时排队等它回话是等不到的，直接报卡死，玩家数用最后一次正常 tick 的
        if (ServerHealth.isFrozen()) {
            reply.accept("【服务器状态】\n"
                    + "服务器主线程无响应 " + ServerHealth.frozenSeconds() + " 秒\n"
                    + "卡死前在线 " + ServerHealth.lastOnline() + " 人\n"
                    + "发送 " + config.commandPrefix + "重启 可强制重启");
            return;
        }
        onMainThread(() -> {
            PlayerList playerList = server.getPlayerList();

            List<String> names = new ArrayList<>();
            for (ServerPlayer p : playerList.getPlayers()) {
                if (!VanishService.isVanished(p)) {
                    names.add(p.getGameProfile().getName());
                }
            }
            names.sort(String::compareToIgnoreCase);

            int online = names.size();
            int max = playerList.getMaxPlayers();
            boolean wlOn = playerList.isUsingWhitelist();
            int wlCount = playerList.getWhiteList().getUserList().length;

            StringBuilder sb = new StringBuilder();
            sb.append(LINE).append('\n');
            sb.append("🏰 服务器状态\n");
            sb.append(LINE).append('\n');
            sb.append("👥 在线   ").append(online).append(" / ").append(max).append('\n');
            sb.append("📋 白名单 ").append(wlCount).append(" 人 · ")
                    .append(wlOn ? "已启用" : "未启用").append('\n');
            sb.append("⏱ 运行   ").append(formatUptime()).append('\n');
            sb.append("💾 内存   ").append(memoryText()).append('\n');
            sb.append(LINE).append('\n');
            if (names.isEmpty()) {
                sb.append("😴 现在没有玩家在线");
            } else {
                sb.append("🎮 在线玩家（").append(online).append("）：");
                for (int i = 0; i < names.size(); i++) {
                    sb.append('\n').append("  ").append(i + 1).append(". ").append(names.get(i));
                }
            }
            reply.accept(sb.toString());
        });
    }

    // ==================== 内部工具 ====================
    private static String memoryText() {
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576L;
        long maxMb = rt.maxMemory() / 1048576L;
        return usedMb + " / " + maxMb + " MB";
    }

    /** 运行时长：x 天 x 小时 x 分 x 秒。 */
    private String formatUptime() {
        long totalSec = Math.max(0, server.getTickCount() / 20);
        long d = totalSec / 86400;
        long h = (totalSec % 86400) / 3600;
        long m = (totalSec % 3600) / 60;
        long s = totalSec % 60;
        StringBuilder sb = new StringBuilder();
        if (d > 0) sb.append(d).append(" 天 ");
        if (d > 0 || h > 0) sb.append(h).append(" 小时 ");
        if (d > 0 || h > 0 || m > 0) sb.append(m).append(" 分 ");
        sb.append(s).append(" 秒");
        return sb.toString();
    }

    private void onMainThread(Runnable task) {
        try {
            if (server.isSameThread()) {
                task.run();
            } else {
                server.execute(task);
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 主线程调度失败: {}", e.toString());
        }
    }
}
