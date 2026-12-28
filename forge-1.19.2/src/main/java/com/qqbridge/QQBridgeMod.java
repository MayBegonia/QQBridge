package com.qqbridge;

import com.mojang.logging.LogUtils;
import com.qqbridge.bot.CommandHandler;
import com.qqbridge.config.BindingStore;
import com.qqbridge.config.ModConfig;
import com.qqbridge.config.PlayerWallet;
import com.qqbridge.onebot.OneBotClient;
import com.qqbridge.service.EconomyService;
import com.qqbridge.service.AdminCommandService;
import com.qqbridge.service.ChunkResetService;
import com.qqbridge.service.DailyBubbleService;
import com.qqbridge.service.ItemBanService;
import com.qqbridge.service.RestartService;
import com.qqbridge.service.ServerStatusService;
import com.qqbridge.service.SweepMobWhitelist;
import com.qqbridge.service.SweepService;
import com.qqbridge.service.WhitelistService;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * QQBridge —— Minecraft Forge 1.20.1 QQ 机器人桥接 Mod（服务端）。
 * <p>
 * 命令：/白名单+确认（两步）、/移除白名单、/签到、/余额、/今日运势、/劈 @某人、
 * /tps、/状态、/帮助；/重启服务器（防滥用）、/ban、/ban-ip、/查看日志、
 * /删除区块、/封禁物品（后五项仅管理员）。作者署名仅见于启动日志。
 * <p>
 * 自带诊断：加载时会打横幅日志，启动后每 5 分钟一次心跳日志，
 * 游戏内可用 /qqbridge 查看版本与 QQ 连接状态。
 */
@Mod(QQBridgeMod.MOD_ID)
public class QQBridgeMod {

    public static final String MOD_ID = "qqbridge";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static volatile QQBridgeMod INSTANCE;

    private volatile OneBotClient botClient;
    private volatile BindingStore bindingStore;
    private volatile PlayerWallet wallet;
    private volatile ModConfig config;
    private volatile EconomyService economyService;
    private volatile DailyBubbleService dailyBubble;
    private volatile Thread exitWatch;
    private volatile MinecraftServer server;

    public QQBridgeMod() {
        INSTANCE = this;
        MinecraftForge.EVENT_BUS.register(this);
        // 加载期横幅：只要这一行出现，就说明 mod 真的被加载了（在配置读取之前）
        LOGGER.info("[QQBridge] ===== QQBridge v{} 已加载（Forge 1.20.1 服务端）=====", modVersion());
    }

    /** 当前 mod 实例（供游戏内诊断指令使用）。 */
    public static QQBridgeMod instance() {
        return INSTANCE;
    }

    /** 当前配置（可能为 null：未走到服务器启动阶段）。 */
    public ModConfig config() {
        return config;
    }

    /** 当前 OneBot 客户端（可能为 null）。 */
    public OneBotClient client() {
        return botClient;
    }

    /** 当前服务器实例（可能为 null）。 */
    public MinecraftServer server() {
        return server;
    }

    /** 真实版本号：直接读 FML 的 mod 元数据，不靠硬编码。 */
    public static String modVersion() {
        try {
            return ModList.get().getModContainerById(MOD_ID)
                    .map(c -> c.getModInfo().getVersion().toString())
                    .orElse("未知");
        } catch (Throwable t) {
            return "未知";
        }
    }

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        try {
            MinecraftServer server = event.getServer();
            this.server = server;
            Path gameDir = FMLPaths.GAMEDIR.get();
            Path configFile = gameDir.resolve("config").resolve(MOD_ID + ".json");
            ModConfig cfg = ModConfig.load(configFile);
            this.config = cfg;
            LOGGER.info("[QQBridge] 配置加载完成。OneBot WS: {}", cfg.wsUrl);
            SweepService.validate(cfg);
            SweepMobWhitelist.load(gameDir.resolve("config").resolve(MOD_ID + "-sweepmobs.json"));
            LOGGER.info("[QQBridge] 重启策略: {} (mode={})", cfg.effectiveRestartMode(), cfg.restartMode);
            if (cfg.allowedGroups == null || cfg.allowedGroups.isEmpty()) {
                LOGGER.warn("[QQBridge] 群白名单为空：机器人不会响应任何群！请在 config/qqbridge.json 的 allowedGroups 里填群号");
            } else {
                LOGGER.info("[QQBridge] 允许的群: {}", cfg.allowedGroups);
            }
            LOGGER.info("[QQBridge] QQBridge by {}（作者水印，仅显示于启动日志）", cfg.watermark);

            BindingStore bindings = new BindingStore(gameDir.resolve("config").resolve(MOD_ID + "-bindings.json"));
            bindings.load();
            this.bindingStore = bindings;

            PlayerWallet playerWallet = new PlayerWallet(gameDir.resolve("config").resolve(MOD_ID + "-wallet.json"));
            playerWallet.load();
            this.wallet = playerWallet;

            // 经济系统尽早初始化（红包/转账依赖它）
            playerWallet.adminCheck = qq -> cfg.isAdmin(qq);
            this.economyService = new EconomyService(playerWallet, this::config, this::client);

            
            // 物品封禁
            ItemBanService itemBanService = new ItemBanService(
                    gameDir.resolve("config").resolve(MOD_ID + "-banneditems.json"), cfg.itemBanEnabled);
            itemBanService.load();
            ItemBanService.setInstance(itemBanService);
            LOGGER.info("[QQBridge] 物品封禁: {}（名单 {} 个，可识别物品 {} 个＝原版+模组）",
                    cfg.itemBanEnabled ? "已启用" : "未启用", itemBanService.list().size(), ItemBanService.registrySize());

            WhitelistService whitelistService = new WhitelistService(server, cfg, bindings, gameDir);
            RestartService restartService = new RestartService(server, cfg);
            ServerStatusService statusService = new ServerStatusService(server, cfg);
            AdminCommandService adminService = new AdminCommandService(server, cfg);
            CommandHandler handler = new CommandHandler(cfg, server, gameDir, whitelistService,
                    restartService, statusService, adminService, playerWallet, itemBanService);
            OneBotClient client = new OneBotClient(cfg, handler);
            handler.attachClient(client);
            this.botClient = client;
            LOGGER.info("[QQBridge] Mod 已就绪，等待服务器完全启动后连接 QQ……");
        } catch (Throwable t) {
            // 关键：任何初始化异常都要带上 [QQBridge] 前缀，方便在控制台里搜到
            LOGGER.error("[QQBridge] 启动初始化失败（mod 已加载，但 QQ 功能不可用）: {}", t.toString(), t);
        }
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        OneBotClient client = this.botClient;
        if (client != null) {
            client.start();
        }
            if (this.economyService != null) { this.economyService.start(); }
        startDailyBubble();
        startExitWatch();
    }

    /**
     * 服务器主线程死了就结束整个进程，交给面板重新拉起。
     * <p>
     * 为什么需要：服务器崩溃时主线程抛出异常后直接退出，但别的 mod 可能还有<b>非守护线程</b>
     * 挂着（FTB Backups 的 quartz 线程就是典型），导致 JVM 永远不退出 ——
     * 面板看到进程还在，就当作"运行中"，永远不会重启；
     * 玩家全被踢、QQ 机器人却还活着，形成"假死"。
     * <p>
     * 这里每 5 秒检查一次服务器线程，确认它已经结束就 {@code halt}。
     * 正常关服时进程本来就要退出，halt 只是省掉等待。
     */
    private void startExitWatch() {
        if (exitWatch != null) {
            return;
        }
        final Thread serverThread = Thread.currentThread();
        try {
            Thread t = new Thread(() -> {
                while (true) {
                    try {
                        Thread.sleep(5000L);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!serverThread.isAlive()) {
                        LOGGER.warn("[QQBridge] 服务器主线程已结束，强制退出进程，等待面板自动重启");
                        try {
                            Thread.sleep(3000L);
                        } catch (InterruptedException ignored) {
                            // 继续退出
                        }
                        Runtime.getRuntime().halt(1);
                    }
                }
            }, "qqbridge-exit-watch");
            t.setDaemon(true);
            t.start();
            this.exitWatch = t;
            LOGGER.info("[QQBridge] 已启动退出守护：服务器主线程一旦结束就强制退出进程");
        } catch (Throwable e) {
            LOGGER.warn("[QQBridge] 退出守护启动失败: {}", e.toString());
        }
    }

    /** 每日冒泡打卡（默认凌晨 0 点自动在群里发一条）。 */
    private void startDailyBubble() {
        if (dailyBubble != null) {
            return;
        }
        try {
            ModConfig cfg = this.config;
            OneBotClient client = this.botClient;
            if (cfg == null || client == null) {
                return;
            }
            DailyBubbleService svc = new DailyBubbleService(cfg, FMLPaths.GAMEDIR.get(), client);
            this.dailyBubble = svc;
            svc.start();
        } catch (Throwable t) {
            LOGGER.warn("[QQBridge] 每日冒泡启动失败: {}", t.toString());
        }
    }


    /** 端到端探测结果：Mod→NapCat 通不通，以及 NapCat 里的 QQ 账号在不在线。 */
    public static final class Probe {
        public boolean napCatConnected;
        public String appName = "";
        public String appVersion = "";
        public boolean loginOk;
        public long userId;
        public String nickname = "";
        public boolean haveStatus;
        public boolean online;
        public boolean good;
        public String error = "";

        /** 一行纯文本（写日志用，不带颜色代码）。 */
        public String logLine() {
            if (!napCatConnected) {
                return "未连接 NapCat" + (error.isEmpty() ? "" : "（" + error + "）");
            }
            StringBuilder sb = new StringBuilder("NapCat ");
            sb.append(appName.isEmpty() ? "?" : appName).append(' ').append(appVersion);
            if (loginOk) {
                sb.append("，QQ账号 ").append(userId);
                if (!nickname.isEmpty()) sb.append('(').append(nickname).append(')');
            }
            if (haveStatus) {
                sb.append(online ? "，账号在线 ✅" : "，账号未在线 ❌（收不到群消息，请重新登录 QQ）");
            }
            if (!error.isEmpty()) sb.append("，部分探测失败: ").append(error);
            return sb.toString();
        }

        /** 多行带颜色（游戏内观看用）。 */
        public String chatReport() {
            StringBuilder sb = new StringBuilder();
            if (!napCatConnected) {
                sb.append("§7NapCat: §c未连接 ❌ §7").append(error);
                return sb.toString();
            }
            sb.append("§7NapCat: §a已连接 ✅ §7(§f")
                    .append(appName.isEmpty() ? "?" : appName).append(' ').append(appVersion).append("§7)\n");
            if (loginOk) {
                sb.append("§7QQ 账号: §a").append(userId);
                if (!nickname.isEmpty()) sb.append(" §f").append(nickname);
                sb.append('\n');
            } else {
                sb.append("§7QQ 账号: §c查询失败\n");
            }
            if (haveStatus) {
                if (online) {
                    sb.append("§7QQ 在线: §a在线 ✅");
                } else {
                    sb.append("§7QQ 在线: §c未在线 ❌\n")
                      .append("§c⚠ 账号未在线：QQ 服务器不会把群消息推过来，机器人不会有任何反应。\n")
                      .append("§c   请在 NapCat 里【退出登录 → 重新登录】QQ。");
                }
            } else {
                sb.append("§7QQ 在线: §c查询失败");
            }
            if (!error.isEmpty()) {
                sb.append("\n§c部分探测失败: §7").append(error);
            }
            return sb.toString();
        }
    }

    private static String str(com.google.gson.JsonObject o, String key) {
        try {
            return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        for (int i = 0; i < 8 && c != null && c.getCause() != null
                && (c instanceof java.util.concurrent.CompletionException
                    || c instanceof java.util.concurrent.ExecutionException); i++) {
            c = c.getCause();
        }
        return c == null ? "未知错误" : c.toString();
    }

    private java.util.concurrent.CompletableFuture<com.google.gson.JsonObject> guarded(
            java.util.concurrent.CompletableFuture<com.google.gson.JsonObject> f, java.util.List<String> errors) {
        return f.exceptionally(ex -> {
            errors.add(rootMessage(ex));
            return null;
        });
    }

    /**
     * 主动探测：向 NapCat 要 版本 / 登录信息 / 运行状态。
     * <p>
     * 这是唯一能区分「Mod 连上了 NapCat」和「NapCat 里的 QQ 账号真的在线」的办法 ——
     * 后者不成立时，机器人看起来一切正常，但发出去的消息会以
     * {@code 1006514 网络连接异常} 失败，群消息也推不过来。
     */
    public java.util.concurrent.CompletableFuture<Probe> probeNapCatAsync(long timeoutMs) {
        final Probe p = new Probe();
        OneBotClient c = this.botClient;
        if (c == null || !c.isConnected()) {
            p.napCatConnected = false;
            p.error = "Mod 未连接 NapCat";
            return java.util.concurrent.CompletableFuture.completedFuture(p);
        }
        p.napCatConnected = true;
        final java.util.List<String> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.CompletableFuture<com.google.gson.JsonObject> ver =
                guarded(c.call("get_version_info", null, timeoutMs), errors);
        java.util.concurrent.CompletableFuture<com.google.gson.JsonObject> login =
                guarded(c.call("get_login_info", null, timeoutMs), errors);
        java.util.concurrent.CompletableFuture<com.google.gson.JsonObject> status =
                guarded(c.call("get_status", null, timeoutMs), errors);
        return ver.thenCombine(login, (a, b) -> new com.google.gson.JsonObject[]{a, b})
                .thenCombine(status, (ab, s) -> new com.google.gson.JsonObject[]{ab[0], ab[1], s})
                .thenApply(arr -> {
                    try {
                        com.google.gson.JsonObject v = arr[0] != null && arr[0].has("data")
                                && arr[0].get("data").isJsonObject() ? arr[0].getAsJsonObject("data") : null;
                        p.appName = str(v, "app_name");
                        p.appVersion = str(v, "app_version");
                    } catch (Exception ignored) {
                    }
                    try {
                        com.google.gson.JsonObject l = arr[1] != null && arr[1].has("data")
                                && arr[1].get("data").isJsonObject() ? arr[1].getAsJsonObject("data") : null;
                        if (l != null) {
                            p.loginOk = true;
                            p.userId = l.has("user_id") ? l.get("user_id").getAsLong() : 0L;
                            p.nickname = str(l, "nickname");
                        }
                    } catch (Exception ignored) {
                    }
                    try {
                        com.google.gson.JsonObject s = arr[2] != null && arr[2].has("data")
                                && arr[2].get("data").isJsonObject() ? arr[2].getAsJsonObject("data") : null;
                        if (s != null) {
                            p.haveStatus = true;
                            p.online = s.has("online") && s.get("online").getAsBoolean();
                            p.good = s.has("good") && s.get("good").getAsBoolean();
                        }
                    } catch (Exception ignored) {
                    }
                    if (!errors.isEmpty()) {
                        p.error = String.join("; ", errors);
                    }
                    return p;
                });
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        BindingStore bindings = this.bindingStore;
        if (bindings != null) {
            bindings.save();
        }
        PlayerWallet w = this.wallet;
        if (w != null) {
            w.save();
        }
        ItemBanService itemBan = ItemBanService.get();
        if (itemBan != null) {
            itemBan.save();
        }
        OneBotClient client = this.botClient;
        this.botClient = null;
        if (client != null) {
            LOGGER.info("[QQBridge] 服务器停止，断开 QQ 连接……");
            client.shutdown();
        }
    }

    /** 世界加载前执行登记在案的区块删除（避免 region 缓存冲突）。 */
    @SubscribeEvent
    public void onServerAboutToStart(ServerAboutToStartEvent event) {
        try {
            Path gameDir = FMLPaths.GAMEDIR.get();
            int n = ChunkResetService.applyPending(gameDir);
            if (n > 0) {
                LOGGER.info("[QQBridge] 启动时已处理 {} 个区块删除请求", n);
            }
        } catch (Exception e) {
            LOGGER.error("[QQBridge] 启动时处理区块删除失败", e);
        }
    }

    /** 工具：确保父目录存在（写配置/绑定/钱包文件用）。 */
    public static void ensureParentDir(Path p) {
        try {
            Path parent = p.getParent();
            if (parent != null) Files.createDirectories(parent);
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 无法创建目录: {}", p, e);
        }
    }
}
