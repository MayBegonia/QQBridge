package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import com.qqbridge.onebot.OneBotClient;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 每日冒泡打卡：到点自动在群里发一条消息（默认凌晨 0 点）。
 * <p>
 * 实现要点：
 * <ul>
 *   <li>每 30 秒检查一次，而不是"算准 24 小时定时"——避免服务器卡顿/休眠造成的时间漂移。</li>
 *   <li>命中条件是"已过目标时间，且还在 10 分钟宽限期内"，这样服务器刚好在 0 点重启也能补发，
 *       但不会在晚上莫名其妙补发一条。</li>
 *   <li>"今天发过了"的记录落盘（config/qqbridge-bubble.txt），服务器重启不会重复发。</li>
 * </ul>
 */
public class DailyBubbleService {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final ModConfig config;
    private final Path stateFile;
    private final OneBotClient client;

    private volatile String lastFiredDay = "";
    private volatile Thread worker;

    public DailyBubbleService(ModConfig config, Path gameDir, OneBotClient client) {
        this.config = config;
        this.client = client;
        this.stateFile = gameDir.resolve("config").resolve("qqbridge-bubble.txt");
        this.lastFiredDay = loadLastFiredDay();
    }

    /** 启动后台线程（每 30 秒检查一次）。 */
    public synchronized void start() {
        if (worker != null) {
            return;
        }
        Thread t = new Thread(this::loop, "qqbridge-bubble");
        t.setDaemon(true);
        worker = t;
        t.start();
        LOGGER.info("[QQBridge] 每日冒泡已启用：每天 {:02d}:{:02d}，群 {}",
                config.dailyBubbleHour, config.dailyBubbleMinute, config.effectiveBubbleGroups());
    }

    private void loop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                check();
            } catch (Throwable t) {
                LOGGER.warn("[QQBridge] 每日冒泡检查出错: {}", t.toString());
            }
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    /** 检查一次：到点且今天还没发过就发。 */
    void check() {
        if (!config.dailyBubbleEnabled) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime target = now.toLocalDate().atTime(config.dailyBubbleHour, config.dailyBubbleMinute);
        // 没到点，或者已经超出 10 分钟宽限期（说明错过了，别在奇怪的时间点补发）
        if (now.isBefore(target) || now.isAfter(target.plusMinutes(10))) {
            return;
        }
        String today = LocalDate.now().format(DATE_FMT);
        if (today.equals(lastFiredDay)) {
            return;
        }
        lastFiredDay = today;
        saveLastFiredDay(today);
        fire();
    }

    private void fire() {
        if (client == null || !client.isConnected()) {
            LOGGER.warn("[QQBridge] 到点冒泡了，但 QQ 没连上（NapCat/隧道问题），本次跳过");
            return;
        }
        for (Long gid : config.effectiveBubbleGroups()) {
            if (gid == null) {
                continue;
            }
            String body = config.dailyBubbleMessage == null ? "" : config.dailyBubbleMessage;
            String prefix = (config.commandPrefix == null || config.commandPrefix.isBlank()) ? "/" : config.commandPrefix;
            body = body.replace("{前缀}", prefix)
                       .replace("{群号}", String.valueOf(gid))
                       .replace("{日期}", LocalDate.now().format(DATE_FMT));
            try {
                client.sendGroupMessage(gid, body);
                LOGGER.info("[QQBridge] 已发送每日冒泡到群 {}", gid);
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 发送每日冒泡失败（群 {}）: {}", gid, e.toString());
            }
        }
    }

    private String loadLastFiredDay() {
        try {
            if (Files.exists(stateFile)) {
                return Files.readString(stateFile, StandardCharsets.UTF_8).trim();
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 读取冒泡状态失败: {}", e.toString());
        }
        return "";
    }

    private void saveLastFiredDay(String day) {
        try {
            Path parent = stateFile.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Files.writeString(stateFile, day, StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 保存冒泡状态失败: {}", e.toString());
        }
    }
}
