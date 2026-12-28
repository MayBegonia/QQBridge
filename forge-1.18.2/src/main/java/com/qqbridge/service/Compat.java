package com.qqbridge.service;

import net.minecraft.Util;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.player.Player;

/** 1.18.2 的聊天播报 API 兼容层（新版签名不同）。 */
public final class Compat {

    private Compat() {
    }

    /** 全服聊天播报（1.18.2：broadcastMessage(Component, ChatType, UUID)）。 */
    public static void broadcast(MinecraftServer server, Component msg) {
        if (server == null || msg == null) {
            return;
        }
        try {
            server.getPlayerList().broadcastMessage(msg, ChatType.SYSTEM, Util.NIL_UUID);
        } catch (Throwable ignored) {
        }
    }

    /** 给单个玩家发消息（1.18.2：sendMessage(Component, UUID)）。 */
    public static void send(Player player, Component msg) {
        if (player == null || msg == null) {
            return;
        }
        try {
            player.sendMessage(msg, Util.NIL_UUID);
        } catch (Throwable ignored) {
        }
    }
}
