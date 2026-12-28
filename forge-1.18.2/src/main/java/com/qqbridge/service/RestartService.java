package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import com.qqbridge.onebot.QMessage;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 重启服务：两种策略（见 ModConfig.restartMode）：
 * <ul>
 *   <li>panel_api —— 调用翼龙面板客户端 API 让面板执行 restart（推荐，最可靠）；</li>
 *   <li>graceful_stop —— 广播倒计时后保存退出，需要面板/启动脚本把进程再拉起来。</li>
 * </ul>
 */
public class RestartService {

    private static final Logger LOGGER = LogUtils.getLogger();

    private final MinecraftServer server;
    private final ModConfig config;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "qqbridge-restart");
        t.setDaemon(true);
        return t;
    });

    public RestartService(MinecraftServer server, ModConfig config) {
        this.server = server;
        this.config = config;
    }

    /**
     * 请求重启。@param triggerMsg 触发命令的 QQ 消息（用于回执）
     */
    public void requestRestart(int delaySeconds, QMessage triggerMsg, Consumer<String> ack) {
        // 主线程卡死：排队等它是等不到的，直接强制重启
        if (ServerHealth.isFrozen()) {
            forceRestartFrozen(ack);
            return;
        }
        String mode = config.effectiveRestartMode();
        String modeText = "panel_api".equals(mode) ? "通过翼龙面板重启" : "优雅关服（等待面板/脚本拉起）";
        ack.accept("已收到重启请求。");
        broadcast("【QQ】管理员通过 QQ 触发了服务器重启");

        scheduler.schedule(() -> {
            try {
                server.execute(() -> executeRestart(mode));
            } catch (Exception e) {
                LOGGER.error("[QQBridge] 调度重启任务失败", e);
            }
        }, delaySeconds, TimeUnit.SECONDS);
    }

    private void executeRestart(String mode) {
        if ("panel_api".equals(mode)) {
            if (!config.isPanelConfigured()) {
                broadcast("【QQ】面板 API 未配置完整，无法通过面板重启！");
                LOGGER.error("[QQBridge] panel_api 模式但面板配置缺失 baseUrl/apiKey/serverIdentifier");
                if (config.panelFallbackToGracefulStop) {
                    gracefulStop();
                }
                return;
            }
            // API 请求走工作线程，避免阻塞主线程
            scheduler.execute(() -> {
                try {
                    String result = PterodactylPanel.restart(
                            config.panelBaseUrl,
                            config.panelApiKey,
                            config.panelServerIdentifier);
                    LOGGER.info("[QQBridge] 面板重启请求结果: {}", result);
                    if (result.startsWith("OK")) {
                        onMainThread(() -> broadcast("【QQ】面板已受理重启请求，服务器即将重启……"));
                    } else {
                        onMainThread(() -> {
                            broadcast("【QQ】面板重启请求失败：" + result);
                            if (config.panelFallbackToGracefulStop) {
                                gracefulStop();
                            }
                        });
                    }
                } catch (Exception e) {
                    LOGGER.error("[QQBridge] 调用翼龙面板 API 失败", e);
                    onMainThread(() -> {
                        broadcast("【QQ】面板 API 调用失败：" + e.getMessage());
                        if (config.panelFallbackToGracefulStop) {
                            gracefulStop();
                        }
                    });
                }
            });
        } else {
            gracefulStop();
        }
    }

    /** 优雅关服：等价于在控制台执行 stop（保存世界后退出）。 */
    private void gracefulStop() {
        broadcast("【QQ】服务器正在保存并关闭，等待面板/脚本重新拉起……");
        LOGGER.info("[QQBridge] 执行优雅关服 (stop)");
        try {
            server.getCommands().performCommand(server.createCommandSourceStack(), "stop");
        } catch (Exception e) {
            LOGGER.error("[QQBridge] 执行 stop 命令失败，尝试 halt", e);
            try {
                server.halt(false);
            } catch (Exception e2) {
                LOGGER.error("[QQBridge] halt 失败", e2);
            }
        }
    }

    /**
     * 主线程卡死时的强制重启：不经过主线程，直接让面板重启或结束进程。
     * <p>
     * 卡死状态下 {@code server.execute()} 永远不会执行、{@code stop} 命令也跑不了，
     * 所以这里只做两件事：能调面板就让面板重启；否则直接 {@code halt}，交给面板/脚本拉起。
     */
    private void forceRestartFrozen(Consumer<String> ack) {
        String mode = config.effectiveRestartMode();
        boolean viaPanel = "panel_api".equals(mode) && config.isPanelConfigured();
        LOGGER.warn("[QQBridge] 检测到主线程卡死 {} 秒，进入强制重启，mode={}, viaPanel={}",
                ServerHealth.frozenSeconds(), mode, viaPanel);
        ack.accept("服务器主线程无响应 " + ServerHealth.frozenSeconds() + " 秒，正在强制重启。");
        scheduler.execute(() -> {
            if (viaPanel) {
                try {
                    String result = PterodactylPanel.restart(
                            config.panelBaseUrl,
                            config.panelApiKey,
                            config.panelServerIdentifier);
                    LOGGER.info("[QQBridge] 强制重启面板返回: {}", result);
                    if (result != null && result.startsWith("OK")) {
                        return;
                    }
                } catch (Exception e) {
                    LOGGER.error("[QQBridge] 强制重启调用面板失败", e);
                }
            }
            hardHalt();
        });
    }

    /** 直接结束 JVM，交给面板/启动脚本重新拉起。 */
    private void hardHalt() {
        LOGGER.warn("[QQBridge] 主线程卡死且无法通过面板重启，执行 halt 结束进程");
        try {
            Runtime.getRuntime().halt(1);
        } catch (Throwable ignored) {
            // 已经要退出了，忽略
        }
    }

    private void broadcast(String text) {
        try {
            com.qqbridge.service.Compat.broadcast(server, new net.minecraft.network.chat.TextComponent(text));
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 广播失败: {}", e.toString());
        }
    }

    private void onMainThread(Runnable r) {
        try {
            if (server.isSameThread()) {
                r.run();
            } else {
                server.execute(r);
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 主线程调度失败: {}", e.toString());
        }
    }
}
