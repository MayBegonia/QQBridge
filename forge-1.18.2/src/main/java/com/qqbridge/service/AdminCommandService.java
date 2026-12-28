package com.qqbridge.service;

import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.GameProfileCache;
import net.minecraft.server.players.IpBanList;
import net.minecraft.server.players.IpBanListEntry;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.players.UserBanList;
import net.minecraft.server.players.UserBanListEntry;
import org.slf4j.Logger;

import java.util.Date;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 管理员封禁服务（仅 adminQQs 指定的 QQ 可用）：
 * /ban 玩家名 [原因]、/ban-ip IP或在线玩家名 [原因]。
 * 支持离线服：从未进服的玩家按离线 UUID 封禁（与客户端进服时一致）。
 */
public class AdminCommandService {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Pattern NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_]{1,16}$");
    private static final Pattern IP_PATTERN = Pattern.compile("^[0-9a-fA-F:.]+$");

    private final MinecraftServer server;
    private final ModConfig config;

    public AdminCommandService(MinecraftServer server, ModConfig config) {
        this.server = server;
        this.config = config;
    }

    /** /ban <玩家名> [原因] */
    public void banPlayer(String rawName, String reason, Consumer<String> reply) {
        onMainThread(() -> {
            String name = rawName.trim();
            if (!NAME_PATTERN.matcher(name).matches()) {
                reply.accept("封禁失败：" + name + " 不是合法的玩家名");
                return;
            }
            PlayerList playerList = server.getPlayerList();
            UserBanList bans = playerList.getBans();
            // ⚠️ 必须用带 UUID 的档案：UserBanList 按 UUID 索引
            // （getKeyForUser 返回 getId().toString()），null UUID 会空指针。2026-09 修。
            GameProfile profile = resolveProfile(name);
            if (profile == null || profile.getId() == null) {
                reply.accept("封禁失败：" + name + "（无法生成玩家档案）");
                return;
            }
            if (bans.isBanned(profile)) {
                reply.accept("玩家 " + name + " 已在封禁列表中");
                return;
            }
            String banReason = (reason == null || reason.isBlank()) ? "由 QQ 管理员封禁" : reason.trim();
            try {
                bans.add(new UserBanListEntry(profile, new Date(), "QQBridge", null, banReason));
                bans.save();
            } catch (Exception e) {
                LOGGER.error("[QQBridge] 写入封禁列表失败 name={}", name, e);
                reply.accept("封禁失败：" + name + "（写入封禁列表出错，见服务器日志）");
                return;
            }
            // 在线则直接踢出
            ServerPlayer sp = playerList.getPlayerByName(name);
            if (sp != null) {
                try {
                    sp.connection.disconnect(new net.minecraft.network.chat.TranslatableComponent("multiplayer.disconnect.banned"));
                } catch (Exception e) {
                    LOGGER.warn("[QQBridge] 踢出在线玩家失败 name={}", name, e);
                }
            }
            String msg = "已封禁 " + name + "（原因：" + banReason + "）";
            LOGGER.info("[QQBridge] {}", msg);
            broadcast("【QQ】" + msg);
            reply.accept(msg);
        });
    }

    /** /ban-ip <IP或在线玩家名> [原因] */
    public void banIp(String target, String reason, Consumer<String> reply) {
        onMainThread(() -> {
            String t = target.trim();
            String ip = null;
            String showName = t;
            if (IP_PATTERN.matcher(t).matches() && (t.contains(".") || t.contains(":"))) {
                ip = t; // 用户直接给了 IP
            } else {
                // 尝试按在线玩家名取其 IP
                ServerPlayer sp = server.getPlayerList().getPlayerByName(t);
                if (sp == null) {
                    reply.accept("ban-ip 失败：既不是 IP 也不是在线玩家名（离线玩家请先让其上线或用 IP 封禁）");
                    return;
                }
                ip = sp.getIpAddress();
                showName = t + "（IP " + ip + "）";
            }
            PlayerList playerList = server.getPlayerList();
            IpBanList ipBans = playerList.getIpBans();
            if (ipBans.get(ip) != null) {
                reply.accept("IP " + ip + " 已在封禁列表中");
                return;
            }
            String banReason = (reason == null || reason.isBlank()) ? "由 QQ 管理员封禁" : reason.trim();
            try {
                ipBans.add(new IpBanListEntry(ip, new Date(), "QQBridge", null, banReason));
                ipBans.save();
            } catch (Exception e) {
                LOGGER.error("[QQBridge] 写入 IP 封禁列表失败 ip={}", ip, e);
                reply.accept("封禁失败：" + ip + "（见服务器日志）");
                return;
            }
            // 该 IP 的在线玩家一并踢出
            String finalIp = ip;
            for (ServerPlayer p : playerList.getPlayers()) {
                try {
                    if (finalIp.equals(p.getIpAddress())) {
                        p.connection.disconnect(new net.minecraft.network.chat.TranslatableComponent("multiplayer.disconnect.banned"));
                    }
                } catch (Exception e) {
                    LOGGER.warn("[QQBridge] 踢出玩家失败 {}", p.getName().getString(), e);
                }
            }
            String msg = "已封禁 IP " + showName + "（原因：" + banReason + "）";
            LOGGER.info("[QQBridge] {}", msg);
            broadcast("【QQ】" + msg);
            reply.accept(msg);
        });
    }

    /** 解析玩家档案：优先用户缓存，其次按离线 UUID 生成（与白名单逻辑一致）。 */
    private GameProfile resolveProfile(String name) {
        GameProfileCache cache = server.getProfileCache();
        if (cache != null) {
            try {
                Optional<GameProfile> cached = cache.get(name);
                if (cached.isPresent()) {
                    return cached.get();
                }
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 查询用户缓存失败 name={}", name, e);
            }
        }
        return new GameProfile(
                UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                name);
    }

    private void broadcast(String text) {
        try {
            com.qqbridge.service.Compat.broadcast(server, new net.minecraft.network.chat.TextComponent(text));
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 游戏内广播失败: {}", e.toString());
        }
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
