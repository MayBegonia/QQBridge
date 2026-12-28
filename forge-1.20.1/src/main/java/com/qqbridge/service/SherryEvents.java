package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.QQBridgeMod;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

/**
 * 垃圾桶（自动清理）的启动挂载。
 * <p>
 * 单独放一个类，是为了不动 {@link QQBridgeMod}（那个文件由上级统一维护）：
 * 服务器完全启动后把 {@link SweepService} 拉起来。
 */
@Mod.EventBusSubscriber(modid = QQBridgeMod.MOD_ID)
public class SherryEvents {

    private static final Logger LOGGER = LogUtils.getLogger();

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        try {
            SweepService.start(event.getServer());
        } catch (Throwable t) {
            LOGGER.warn("[QQBridge] 垃圾桶启动失败: {}", t.toString(), t);
        }
    }
}
