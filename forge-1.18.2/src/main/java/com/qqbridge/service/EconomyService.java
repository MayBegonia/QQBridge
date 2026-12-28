package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import com.qqbridge.config.PlayerWallet;
import com.qqbridge.onebot.OneBotClient;
import org.slf4j.Logger;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 经济系统的总调度：红包过期检查 + 钱包云同步，每秒一次。
 * 单线程守护线程，不碰服务器主线程。
 */
public final class EconomyService {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static EconomyService INSTANCE;

    private final CloudWallet cloud;
    private final RedPacketService red;
    private ScheduledExecutorService exec;

    public EconomyService(PlayerWallet wallet, Supplier<ModConfig> cfg, Supplier<OneBotClient> client) {
        this.cloud = new CloudWallet(wallet, cfg, client);
        this.red = new RedPacketService(wallet, cfg, client);
        INSTANCE = this;
    }

    public static EconomyService get() {
        return INSTANCE;
    }

    public CloudWallet cloud() {
        return cloud;
    }

    public RedPacketService red() {
        return red;
    }

    public synchronized void start() {
        if (exec != null) {
            return;
        }
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "qqbridge-economy");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleAtFixedRate(this::tick, 5L, 1L, TimeUnit.SECONDS);
        LOGGER.info("[QQBridge] 经济服务已启动（红包过期检查 + 钱包云同步）");
    }

    private void tick() {
        long now = System.currentTimeMillis();
        try {
            red.tick(now);
        } catch (Throwable t) {
            LOGGER.warn("[QQBridge] 红包检查异常: {}", t.toString());
        }
        try {
            cloud.tick(now);
        } catch (Throwable t) {
            LOGGER.warn("[QQBridge] 钱包云同步异常: {}", t.toString());
        }
    }

    public synchronized void shutdown() {
        try {
            red.refundAll();
        } catch (Throwable ignored) {
        }
        try {
            cloud.flushNow();
        } catch (Throwable ignored) {
        }
        if (exec != null) {
            exec.shutdownNow();
            exec = null;
        }
    }
}