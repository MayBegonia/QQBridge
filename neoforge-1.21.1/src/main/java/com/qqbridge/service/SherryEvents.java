package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.QQBridgeMod;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import org.slf4j.Logger;

/**
 * 扫地（垃圾桶）的启动挂载。
 * <p>
 * 单独放一个类，是为了不动 {@link QQBridgeMod}（那个文件由上级统一维护）：
 * 服务器完全启动后把 {@link SweepService} 拉起来。
 */
@EventBusSubscriber(modid = QQBridgeMod.MOD_ID, bus = EventBusSubscriber.Bus.GAME)
public class SherryEvents {

    private static final Logger LOGGER = LogUtils.getLogger();

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        try {
            SweepService.start(event.getServer());
        } catch (Throwable t) {
            LOGGER.warn("[QQBridge] 垃圾桶扫地启动失败: {}", t.toString(), t);
        }
    }
}
