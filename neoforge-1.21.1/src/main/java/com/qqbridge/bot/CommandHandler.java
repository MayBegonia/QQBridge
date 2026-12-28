package com.qqbridge.bot;

import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import com.qqbridge.config.PlayerWallet;
import com.qqbridge.onebot.OneBotClient;
import com.qqbridge.onebot.QMessage;
import com.qqbridge.service.AdminCommandService;
import com.qqbridge.service.ChunkResetService;
import com.qqbridge.service.ItemBanService;
import com.qqbridge.service.RestartService;
import com.qqbridge.service.ServerStatusService;
import com.qqbridge.service.SweepService;
import com.qqbridge.service.EconomyService;
import com.qqbridge.service.WhitelistService;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * QQ 命令处理。
 * <p>
 * 命令一览（前缀默认 /）：
 * 白名单两步确认 / 移除白名单 / 签到 / 余额 / 劈 @某人(50硬币·每日一次) / tps / 状态 / 帮助，
 * 重启服务器（防滥用）、ban / ban-ip / 查看日志 / 删除区块、
 * 设置清怪 / 设置清掉落物（均仅 adminQQs 可用）。
 * <p>
 * 另有一类"钓鱼"命令：{@code /op}、{@code /gamemode} 这种游戏内管理员指令，
 * 在 QQ 里发会被当成"要花 1000 硬币"的付费服务（见 {@link #FAKE_ADMIN_CMDS}）。
 */
public class CommandHandler {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 命令冷却：key = 用户ID + 命令名 → 上次触发时间 */
    private final java.util.Map<String, Long> cooldowns = new ConcurrentHashMap<>();
    /** 合批发送线程（欢迎语 / 抢红包结果合并成一条） */
    private final ScheduledExecutorService batcher = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "qqbridge-batch");
        t.setDaemon(true);
        return t;
    });
    /** 待合并的抢红包结果：group → (qq → 文本) */
    private final java.util.Map<Long, java.util.Map<Long, String>> grabBuf = new ConcurrentHashMap<>();
    /** 待确认的清档请求：QQ → [玩家名, 过期时间] */
    private final java.util.Map<Long, String[]> pendingWipe = new ConcurrentHashMap<>();

    /** 冷却检查：返回 true 表示这次可以处理（并刷新时间戳）。 */
    private boolean cooled(long userId, String key, long windowMs) {
        String k = userId + ":" + key;
        long now = System.currentTimeMillis();
        Long last = cooldowns.get(k);
        if (last != null && now - last < windowMs) {
            return false;
        }
        cooldowns.put(k, now);
        // 顺手清理过期项，防止无限增长
        if (cooldowns.size() > 2000) {
            cooldowns.entrySet().removeIf(e -> now - e.getValue() > 3600_000L);
        }
        return true;
    }

    /** 抢红包结果合批：同一群 1.2 秒内的结果合成一条。 */
    private void bufferGrab(QMessage msg, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        java.util.Map<Long, String> map = grabBuf.computeIfAbsent(msg.groupId, k -> new java.util.LinkedHashMap<>());
        boolean needSchedule;
        synchronized (map) {
            needSchedule = map.isEmpty();
            map.put(msg.userId, text);
        }
        if (needSchedule) {
            batcher.schedule(() -> flushGrab(msg), 1200, TimeUnit.MILLISECONDS);
        }
    }

    private void flushGrab(QMessage msg) {
        java.util.Map<Long, String> map = grabBuf.remove(msg.groupId);
        if (map == null || map.isEmpty()) {
            return;
        }
        java.util.List<Long> qqs = new java.util.ArrayList<>();
        java.util.List<String> texts = new java.util.ArrayList<>();
        synchronized (map) {
            for (java.util.Map.Entry<Long, String> e : map.entrySet()) {
                qqs.add(e.getKey());
                texts.add(e.getValue());
            }
        }
        OneBotClient c = client;
        if (c != null) {
            c.sendGroupAtMessageMulti(msg.groupId, qqs, texts);
        }
    }

    private static final List<String> CMD_REQUEST = Arrays.asList("白名单", "添加白名单", "加白名单", "申请白名单");
    private static final List<String> CMD_CONFIRM = Arrays.asList("确认", "确认白名单", "确认添加", "confirm");
    private static final List<String> CMD_REMOVE = Arrays.asList("移除白名单", "删除白名单", "removewhitelist");
    private static final List<String> CMD_RESTART = Arrays.asList("重启服务器", "重启", "restart");
    private static final List<String> CMD_BAN = Arrays.asList("ban", "封禁", "封禁玩家");
    private static final List<String> CMD_BAN_IP = Arrays.asList("ban-ip", "banip", "封禁ip", "封禁IP");
    private static final List<String> CMD_DEL_CHUNK = Arrays.asList("删除区块", "重置区块", "chunkreset");
    private static final List<String> CMD_BAN_ITEM = Arrays.asList("封禁物品", "禁用物品", "itemban", "ban物品");
    private static final List<String> CMD_UNBAN_ITEM = Arrays.asList("解禁物品", "解除封禁物品", "unban物品", "解除禁用物品");
    private static final List<String> CMD_ITEM_LIST = Arrays.asList("封禁物品列表", "物品封禁列表", "禁用物品列表");
    private static final List<String> CMD_SIGN = Arrays.asList("签到", "qd", "每日签到");
    private static final List<String> CMD_COINS = Arrays.asList("余额", "硬币", "我的硬币", "balance",
            "查询余额", "查余额", "查硬币", "余额查询");
    private static final List<String> CMD_PI = Arrays.asList("劈", "天雷", "雷劈");
    private static final List<String> CMD_SET_MOB = Arrays.asList("设置清怪", "设置怪物清理", "设置清理生物", "设置清怪间隔");
    private static final List<String> CMD_SET_ITEM = Arrays.asList("设置清掉落物", "设置掉落物清理", "设置清理掉落物", "设置清掉落物间隔");
    private static final List<String> CMD_HELP = Arrays.asList("帮助", "help", "菜单", "menu");
    private static final List<String> CMD_STATUS = Arrays.asList("状态", "status", "服务器状态");
    private static final List<String> CMD_MOVE_LOG = Arrays.asList("移动记录", "移动检测", "movements");
    private static final List<String> CMD_TRANSFER = Arrays.asList("转账", "转币", "转硬币");
    private static final List<String> CMD_REDPACKET = Arrays.asList("发红包", "红包");
    private static final List<String> CMD_GRAB = Arrays.asList("抢", "抢红包", "领红包");
    private static final List<String> CMD_CONSOLE = Arrays.asList("后台", "执行", "控制台", "console", "cmd");
    private static final List<String> CMD_WIPE = Arrays.asList("清档", "删除玩家数据", "重置玩家", "wipeplayer");
    private static final List<String> CMD_CONFIRM_WIPE = Arrays.asList("确认清档", "确认删除玩家数据", "confirmwipe");

    /**
     * "钓鱼"命令：游戏内的管理员指令，在 QQ 里发会被当成付费服务（1000 硬币，扣了也不办事）。
     * <p>
     * 注意：这些判断排在所有真命令<b>之后</b>，所以 {@code /ban}、{@code /重启服务器}
     * 这种本 mod 真有的命令不会被误伤。
     */
    private static final List<String> FAKE_ADMIN_CMDS = Arrays.asList(
            "op", "deop", "gamemode", "gm", "give", "tp", "teleport", "kill", "stop",
            "whitelist", "difficulty", "time", "weather", "gamerule", "xp", "effect",
            "enchant", "summon", "setblock", "fill", "clone", "execute", "tag",
            "spreadplayers", "spectate", "seed", "reload", "save-all", "save-off", "save-on",
            "tellraw", "title", "playsound", "particle", "advancement", "loot", "place",
            "data", "function", "schedule", "forceload", "worldborder", "bossbar",
            "scoreboard", "team", "trigger", "item", "recipe", "clear", "damage",
            "ride", "attribute", "me", "say", "msg", "w", "tell", "list", "banlist",
            "pardon", "pardon-ip", "kick", "defaultgamemode", "setworldspawn", "spawnpoint",
            "transfer", "random", "return", "jfr", "debug", "publish", "chat", "stopsound",
            "music", "swing", "tick", "fetchprofile", "locate", "placefeature", "test");

    /** 钓鱼命令的价格 */
    private static final int FAKE_CMD_COST = 1000;

    /**
     * "你是真人还是人机" 类关键词：只要消息里 @ 了机器人、并且命中这些词，就回一句嘴。
     * 必须 @ 机器人 才会触发，避免乱插话。
     */

    /**
     * 喊"老婆 / 妈妈"之类的一律骂回去。
     * <p>
     * 触发条件：在群里，并且（@ 了机器人 或者 消息本身就是一条 /命令）。
     * 这样普通聊天里出现"妈妈"不会误伤，只有冲机器人喊或者写成命令才会被骂。
     */
    private static final List<String> CREEPY_KEYWORDS = Arrays.asList(
            "老婆", "妈妈", "妈咪", "媳妇", "老婆婆", "老母", "娘");

    /** 这条消息看起来像不像一条 /命令。 */
    private static boolean isCommandLike(String text, String prefix) {
        return prefix != null && !prefix.isEmpty() && text != null && text.startsWith(prefix);
    }

    /** 消息里有没有喊老婆/妈妈之类的词。 */
    private static boolean isCreepyTalk(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String low = text.toLowerCase(Locale.ROOT);
        for (String kw : CREEPY_KEYWORDS) {
            if (low.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static final List<String> PI_FAIL_NO_AT = Arrays.asList(
            "你对着空气劈了个寂寞，@ 一个人或者直接写游戏 ID 再来一发。",
            "没有目标对象！你要劈谁？发 /劈 玩家名 试试。",
            "雷公看了半天：你倒是说个人名啊？");
    private static final List<String> PI_FAIL_POOR = Arrays.asList(
            "余额不足……雷公收费 50 硬币，先去 /签到 打工赚钱吧！",
            "你摸了摸口袋，只有 %d 硬币，请不起雷公。去 /签到 领工资！");
    private static final List<String> PI_FAIL_TARGET = Arrays.asList(
            "%s 不在线，闪电劈了个寂寞。",
            "云层翻涌半天，%s 根本没上线。");
    private static final List<String> PI_OK = Arrays.asList(
            "⚡ 天降正义！一道闪电精准命中 %s，雷公表示这单很爽。",
            "⚡ 咔嚓一声，%s 被劈得外焦里嫩，全场鼓掌。",
            "⚡ 闪电击中了 %s！他发誓再也不抢你的箱子了。");

    private final ModConfig config;
    private final MinecraftServer server;
    private final Path gameDir;
    private final WhitelistService whitelistService;
    private final RestartService restartService;
    private final ServerStatusService statusService;
    private final AdminCommandService adminService;
    private final PlayerWallet wallet;
    private final ItemBanService itemBan;
    private final RestartGuard restartGuard;
    private final Random random = new Random();
    private volatile OneBotClient client;

    public CommandHandler(ModConfig config,
                          MinecraftServer server,
                          Path gameDir,
                          WhitelistService whitelistService,
                          RestartService restartService,
                          ServerStatusService statusService,
                          AdminCommandService adminService,
                          PlayerWallet wallet,
                                        ItemBanService itemBan) {
        this.config = config;
        this.server = server;
        this.gameDir = gameDir;
        this.whitelistService = whitelistService;
        this.restartService = restartService;
        this.statusService = statusService;
        this.adminService = adminService;
        this.wallet = wallet;
        this.itemBan = itemBan;
        this.restartGuard = new RestartGuard(config.restartSpamWindowSeconds, config.restartSpamWarnAt);
    }

    public void attachClient(OneBotClient client) {
        this.client = client;
    }

    /**
     * 有人进群：发欢迎语（讲清白名单怎么申请）。
     * <p>
     * 只在 {@code allowedGroups} 里的群发；不在列表的群静默忽略（避免机器人被拉进别的群就乱说话）。
     * 延迟几秒再发，免得和 QQ 自己的入群提示挤在一起、@ 也渲染不出来。
     */
    public void handleGroupIncrease(long groupId, long userId) {
        if (!config.welcomeEnabled) {
            return;
        }
        if (!config.isGroupAllowed(groupId)) {
            LOGGER.info("[QQBridge] 有人进群 {}，但该群不在 allowedGroups 里，不发欢迎语", groupId);
            return;
        }
        final OneBotClient c = client;
        if (c == null) {
            return;
        }
        String prefix = (config.commandPrefix == null || config.commandPrefix.isBlank()) ? "/" : config.commandPrefix;
        String body = config.welcomeMessage == null ? "" : config.welcomeMessage;
        body = body.replace("{前缀}", prefix)
                   .replace("{QQ}", String.valueOf(userId))
                   .replace("{群号}", String.valueOf(groupId));
        final String text = body;
        final boolean at = config.welcomeAtNewMember;
        Runnable send = () -> {
            try {
                if (at) {
                    c.sendGroupAtMessage(groupId, userId, text);
                } else {
                    c.sendGroupMessage(groupId, text);
                }
                LOGGER.info("[QQBridge] 已发送进群欢迎语：群 {} 新成员 {}", groupId, userId);
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 发送进群欢迎语失败: {}", e.toString());
            }
        };
        int delay = config.welcomeDelaySeconds;
        if (delay <= 0) {
            send.run();
        } else {
            java.util.concurrent.CompletableFuture
                    .delayedExecutor(delay, java.util.concurrent.TimeUnit.SECONDS)
                    .execute(send);
        }
    }

    public void handle(QMessage msg) {
        if (msg == null || msg.text == null || msg.text.isBlank()) {
            return;
        }
        String text = msg.text.trim();

        // ---- 权限与可用范围 ----
        if (msg.isPrivate()) {
            // 管理员私聊随时可用，方便测试；普通玩家要 allowPrivate 打开才能私聊
            if (!config.isAdmin(msg.userId)) {
                return;
            }
        } else if (msg.isGroup()) {
            if (!config.isGroupAllowed(msg.groupId)) {
                return; // 群不在允许列表，静默忽略
            }
        } else {
            return;
        }

        String prefix = config.commandPrefix;

        // ---- 喊老婆/妈妈的，一律回一句 ----
        if (msg.isGroup() && (msg.isAtSelf() || isCommandLike(text, prefix)) && isCreepyTalk(text)) {
            replyAt(msg, "恶心，滚");
            return;
        }

        if (prefix != null && !prefix.isEmpty()) {
            if (!text.startsWith(prefix)) {
                return; // 无前缀，不是命令
            }
            text = text.substring(prefix.length()).trim();
        }
        if (text.isEmpty()) {
            return;
        }

        String[] parts = text.split("\\s+");
        String cmd = parts[0];
        List<String> args = new ArrayList<>(Arrays.asList(parts).subList(1, parts.length));
        String cmdKey = cmd.toLowerCase(Locale.ROOT);

        try {
            if (contains(CMD_REQUEST, cmdKey, cmd)) {
                handleRequest(msg, args);
            } else if (contains(CMD_CONFIRM_WIPE, cmdKey, cmd)) {
                handleConfirmWipe(msg);
            } else if (contains(CMD_CONFIRM, cmdKey, cmd)) {
                handleConfirm(msg, args);
            } else if (contains(CMD_REMOVE, cmdKey, cmd)) {
                handleRemove(msg, args);
            } else if (contains(CMD_RESTART, cmdKey, cmd)) {
                handleRestart(msg, args);
            } else if (contains(CMD_BAN, cmdKey, cmd)) {
                handleBan(msg, args, false);
            } else if (contains(CMD_BAN_IP, cmdKey, cmd)) {
                handleBan(msg, args, true);
            } else if (contains(CMD_DEL_CHUNK, cmdKey, cmd)) {
                handleDelChunk(msg, args);
            } else if (contains(CMD_ITEM_LIST, cmdKey, cmd)) {
                handleItemList(msg);
            } else if (contains(CMD_UNBAN_ITEM, cmdKey, cmd)) {
                handleItemBan(msg, args, true);
            } else if (contains(CMD_BAN_ITEM, cmdKey, cmd)) {
                handleItemBan(msg, args, false);
            } else if (contains(CMD_SIGN, cmdKey, cmd)) {
                handleSign(msg);
            } else if (contains(CMD_COINS, cmdKey, cmd)) {
                handleCoins(msg, args);
            } else if (contains(CMD_PI, cmdKey, cmd)) {
                handlePi(msg, args);
            } else if (contains(CMD_SET_MOB, cmdKey, cmd)) {
                handleSetInterval(msg, args, true);
            } else if (contains(CMD_SET_ITEM, cmdKey, cmd)) {
                handleSetInterval(msg, args, false);
            } else if (contains(CMD_HELP, cmdKey, cmd)) {
                if (config.isAdmin(msg.userId) || cooled(0L, "help", 180_000L)) {
                    reply(msg, helpText(msg));
                }
            } else if (contains(CMD_STATUS, cmdKey, cmd)) {
                if (config.isAdmin(msg.userId) || cooled(0L, "status", 60_000L)) {
                    statusService.reportStatus(replyTo(msg));
                }
            } else if (contains(CMD_MOVE_LOG, cmdKey, cmd)) {
                handleMoveLog(msg, args);
            } else if (contains(CMD_TRANSFER, cmdKey, cmd)) {
                handleTransfer(msg, args);
            } else if (contains(CMD_REDPACKET, cmdKey, cmd)) {
                handleRedPacket(msg, args);
            } else if (contains(CMD_GRAB, cmdKey, cmd)) {
                handleGrab(msg);
            } else if (contains(CMD_CONSOLE, cmdKey, cmd)) {
                handleConsole(msg, args);
            } else if (contains(CMD_WIPE, cmdKey, cmd)) {
                handleWipePlayer(msg, args);
            } else if (contains(FAKE_ADMIN_CMDS, cmdKey, cmd)) {
                handleFakeAdmin(msg, cmd);
            } else {
                reply(msg, "未知命令。发送 /帮助 查看可用命令。");
            }
        } catch (Exception e) {
            LOGGER.error("[QQBridge] 处理命令异常: {}", cmd, e);
            reply(msg, "命令执行出错，请查看服务器日志。");
        }
    }

    /**
     * /余额 —— 查硬币。
     * <ul>
     *   <li>只发 /余额 → 查自己的</li>
     *   <li>/余额 @某人 → 群里 @ 那个人并显示 TA 的硬币</li>
     *   <li>/余额 游戏名 → 查绑定了这个游戏名的 QQ 的硬币</li>
     * </ul>
     */
    private void handleCoins(QMessage msg, List<String> args) {
        // 1) @ 了某人 → 直接 @ TA 播报
        long atQq = msg.firstAt();
        if (atQq != 0L) {
            long coins = wallet.coins(atQq);
            OneBotClient c = client;
            if (c != null && msg.isGroup()) {
                c.sendGroupAtMessage(msg.groupId, atQq, " 💰 硬币：" + coins);
            } else {
                reply(msg, "💰 硬币：" + coins);
            }
            return;
        }
        // 2) 带了游戏名 → 找到绑定的 QQ
        if (!args.isEmpty()) {
            String name = args.get(0).trim();
            Long qq = whitelistService.boundQqOf(name);
            if (qq == null) {
                replyAt(msg, "❌ 没查到 " + name + "：TA 还没用 QQ 绑定过白名单");
                return;
            }
            replyAt(msg, "💰 " + name + " 的硬币：" + wallet.coins(qq));
            return;
        }
        // 3) 什么都没有 → 查自己的
        replyAt(msg, "💰 你的硬币：" + wallet.coins(msg.userId)
                + "\n发 /余额 @某人 可以查别人的");
    }

    /** 第一步：/白名单 <玩家名> 发起申请。 */
    private void handleRequest(QMessage msg, List<String> args) {
        if (args.isEmpty()) {
            replyAt(msg, "用法：" + config.commandPrefix + "白名单 <玩家名>\n例如：/白名单 Steve\n"
                    + "发起后需在有效期内发送：" + config.commandPrefix + "确认 Steve");
            return;
        }
        boolean admin = config.isAdmin(msg.userId);
        whitelistService.requestAdd(msg.userId, admin, args.get(0), replyAtTo(msg));
    }

    /** 第二步：/确认 <玩家名> 真正添加。 */
    private void handleConfirm(QMessage msg, List<String> args) {
        if (args.isEmpty()) {
            replyAt(msg, "用法：" + config.commandPrefix + "确认 <玩家名>\n例如：/确认 Steve");
            return;
        }
        boolean admin = config.isAdmin(msg.userId);
        whitelistService.confirmAdd(msg.userId, admin, args.get(0), replyAtTo(msg));
    }

    private void handleRemove(QMessage msg, List<String> args) {
        if (args.isEmpty()) {
            replyAt(msg, "用法：" + config.commandPrefix + "移除白名单 <玩家名>");
            return;
        }
        boolean admin = config.isAdmin(msg.userId);
        whitelistService.removeWhitelist(msg.userId, admin, args.get(0), replyAtTo(msg));
    }

    private void handleRestart(QMessage msg, List<String> args) {
        // restartAdminOnly = true 时：只有 adminQQs 里的人能发重启指令（在防滥用检查之前拦下）
        if (config.restartAdminOnly && !config.isAdmin(msg.userId)) {
            reply(msg, "只有管理员能重启服务器");
            return;
        }
        boolean admin = config.isAdmin(msg.userId);
        RestartGuard.Action action = restartGuard.check(msg.userId);

        if (action == RestartGuard.Action.MUTE) {
            if (msg.isGroup()) {
                // @ 提示后再次滥用：禁言 + 拒绝执行
                OneBotClient c = client;
                if (c != null) {
                    c.setGroupBan(msg.groupId, msg.userId, config.restartSpamMuteSeconds);
                    // 禁言时长文案跟着配置走（满 1 小时显示为"X 小时"），与 WARN 分支保持一致
                    int muteMin = Math.max(1, config.restartSpamMuteSeconds / 60);
                    String muteText = muteMin >= 60
                            ? (muteMin % 60 == 0 ? (muteMin / 60) + " 小时" : muteMin + " 分钟")
                            : muteMin + " 分钟";
                    c.sendGroupMessage(msg.groupId,
                            "你因短时间内多次请求重启服务器，已被禁言 "
                                    + muteText + "，本次未执行重启。"
                                    + (admin ? "\n（管理员如需重启请使用面板或稍后操作）" : ""));
                }
            }
            LOGGER.warn("[QQBridge] QQ {} 触发重启防滥用，已禁言并拒绝", msg.userId);
            return;
        }

        if (action == RestartGuard.Action.WARN && msg.isGroup()) {
            OneBotClient c = client;
            if (c != null) {
                // 文案必须跟着配置走：以前这里写死了"1 分钟内"，而默认窗口其实是 1 小时，会误导人
                int winMin = Math.max(1, config.restartSpamWindowSeconds / 60);
                int muteMin = Math.max(1, config.restartSpamMuteSeconds / 60);
                String windowText = winMin >= 60
                        ? (winMin % 60 == 0 ? (winMin / 60) + " 小时" : winMin + " 分钟")
                        : winMin + " 分钟";
                String muteText = muteMin >= 60
                        ? (muteMin % 60 == 0 ? (muteMin / 60) + " 小时" : muteMin + " 分钟")
                        : muteMin + " 分钟";
                // 第 2 次到底是"只警告、本次不重启"还是"警告但本次仍执行"，由 restartGuardRefuseOnWarn 决定
                if (config.restartGuardRefuseOnWarn) {
                    c.sendGroupAtMessage(msg.groupId, msg.userId,
                            " 检测到 " + windowText + "内多次请求重启服务器，已警告一次；"
                                    + "【本次没有执行重启】，若再次请求将被禁言 " + muteText + "。");
                } else {
                    c.sendGroupAtMessage(msg.groupId, msg.userId,
                            " 检测到 " + windowText + "内多次请求重启服务器，已警告一次；"
                                    + "若再次请求将被禁言 " + muteText + "，并且这一次仍然会执行重启。");
                }
            }
        }

        // 第 2 次（WARN）在开启拒绝时，直接结束，不再往下走"执行重启"的代码（私聊同样适用）
        if (action == RestartGuard.Action.WARN && config.restartGuardRefuseOnWarn) {
            LOGGER.warn("[QQBridge] QQ {} 触发重启防滥用（第 2 次），已警告并拒绝执行", msg.userId);
            return;
        }

        int delay = config.restartDelaySeconds;
        if (!args.isEmpty()) {
            try {
                int d = Integer.parseInt(args.get(0).trim());
                if (d >= 1 && d <= 300) {
                    delay = d;
                }
            } catch (NumberFormatException ignored) {
                // 非数字，用默认秒数
            }
        }
        restartService.requestRestart(delay, msg, replyTo(msg));
    }

    private void handleBan(QMessage msg, List<String> args, boolean byIp) {
        if (!config.isAdmin(msg.userId)) {
            reply(msg, "该命令仅管理员可用。");
            return;
        }
        if (args.isEmpty()) {
            reply(msg, byIp
                    ? "用法：" + config.commandPrefix + "ban-ip <IP或在线玩家名> [原因]\n例如：/ban-ip 1.2.3.4 开挂；/ban-ip Steve 开挂"
                    : "用法：" + config.commandPrefix + "ban <玩家名> [原因]\n例如：/ban Steve 开挂");
            return;
        }
        String target = args.get(0);
        String reason = args.size() > 1 ? String.join(" ", args.subList(1, args.size())) : "";
        if (byIp) {
            adminService.banIp(target, reason, replyTo(msg));
        } else {
            adminService.banPlayer(target, reason, replyTo(msg));
        }
    }

    /** /封禁物品、/解禁物品（仅管理员，完全禁用：禁合成/拾取/使用/放置，持有即清除）。 */
    private void handleItemBan(QMessage msg, List<String> args, boolean remove) {
        if (!config.isAdmin(msg.userId)) {
            reply(msg, "该命令仅管理员可用。");
            return;
        }
        if (args.isEmpty()) {
            reply(msg, "用法：" + config.commandPrefix + (remove ? "解禁物品" : "封禁物品") + " <物品ID>\n"
                    + "・原版物品：tnt 或 minecraft:tnt\n"
                    + "・模组物品：create:cogwheel，也可写成 create cogwheel\n"
                    + "・只写 cogwheel 时，全模组唯一会自动识别");
            return;
        }
        if (itemBan == null) {
            reply(msg, "物品封禁服务未启用。");
            return;
        }
        // 兼容空格写法：/封禁物品 create cogwheel
        String id = args.get(0);
        if (!id.contains(":") && args.size() >= 2) {
            id = id + ":" + args.get(1);
        }
        String err = remove ? itemBan.remove(id) : itemBan.add(id);
        if (err != null) {
            reply(msg, "操作失败：" + err);
            return;
        }
        ItemBanService.Resolution res = ItemBanService.resolve(id);
        String finalId = res.isOk() ? res.id : ItemBanService.normalize(id);
        reply(msg, (remove ? "✅ 已解禁物品：" : "✅ 已封禁物品：") + finalId
                + "\n（该物品将无法合成/拾取/使用/放置，背包中出现会被自动清除）");
        LOGGER.info("[QQBridge] QQ {} {}物品 {}", msg.userId, remove ? "解禁" : "封禁", finalId);
    }

    /** /封禁物品列表（仅管理员）。 */
    private void handleItemList(QMessage msg) {
        if (!config.isAdmin(msg.userId)) {
            reply(msg, "该命令仅管理员可用。");
            return;
        }
        if (itemBan == null) {
            reply(msg, "物品封禁服务未启用。");
            return;
        }
        List<String> list = itemBan.list();
        if (list.isEmpty()) {
            reply(msg, "当前封禁名单为空。用 " + config.commandPrefix + "封禁物品 <物品ID> 添加。");
            return;
        }
        StringBuilder sb = new StringBuilder("【已封禁物品】共 " + list.size() + " 个\n");
        int shown = 0;
        for (String s : list) {
            if (shown >= 40) {
                sb.append("……（其余 ").append(list.size() - shown).append(" 个已省略）");
                break;
            }
            sb.append("・").append(s).append('\n');
            shown++;
        }
        reply(msg, sb.toString().trim());
    }

    /** /删除区块 x z（仅管理员，主世界，区块坐标）：登记删除，下次重启生效。 */
    private void handleDelChunk(QMessage msg, List<String> args) {
        if (!config.isAdmin(msg.userId)) {
            reply(msg, "该命令仅管理员可用。");
            return;
        }
        if (args.size() < 2) {
            reply(msg, "用法：" + config.commandPrefix
                    + "删除区块 <区块X> <区块Z>\n例如：/删除区块 4 -7（区块坐标，不是方块坐标；仅主世界）");
            return;
        }
        try {
            int x = Integer.parseInt(args.get(0));
            int z = Integer.parseInt(args.get(1));
            List<ChunkResetService.Pending> list = ChunkResetService.loadQueue(gameDir);
            for (ChunkResetService.Pending p : list) {
                if (p.x == x && p.z == z) {
                    reply(msg, "区块 (" + x + ", " + z + ") 已在删除队列中。");
                    return;
                }
            }
            list.add(new ChunkResetService.Pending(x, z));
            ChunkResetService.saveQueue(gameDir, list);
            reply(msg, "✅ 已登记删除区块 (" + x + ", " + z + ")。\n"
                    + "服务器下次重启时该区块存档会被清除并自动重新生成地形。\n"
                    + "现在可发送 /重启服务器 立即生效（请确保该区块附近玩家已离开/已下线）。");
        } catch (NumberFormatException e) {
            reply(msg, "区块坐标必须是整数。用法：/删除区块 <区块X> <区块Z>");
        }
    }

    /** /签到 */
    private void handleSign(QMessage msg) {
        long qq = msg.userId;
        java.util.Optional<PlayerWallet.SignResult> r = wallet.sign(qq);
        if (!r.isPresent()) {
            reply(msg, "你今天已经签到过啦 ☀️\n当前连续 " + wallet.streakOf(qq) + " 天，硬币余额：" + wallet.coins(qq));
            return;
        }
        PlayerWallet.SignResult s = r.get();
        String con = s.consecutive ? "（连续签到加成 +" + (s.gained - PlayerWallet.SIGN_BASE) + "）" : "";
        reply(msg, "✅ 签到成功！本次获得 " + s.gained + " 硬币" + con
                + "\n连续签到第 " + s.streak + " 天\n💰 当前硬币：" + s.coins);
    }

    /**
     * /劈 @某人 或 /劈 玩家名：50 硬币一次，不限次数；命中在线玩家则召唤闪电。
     * <p>
     * 两种写法都支持：@ 一个人（走白名单绑定找游戏名），或者直接写游戏 ID。
     */
    private void handlePi(QMessage msg, List<String> args) {
        long qq = msg.userId;
        long targetQq = msg.firstAt();

        // 先确定要劈谁：@ 优先，其次第一个参数当游戏 ID
        String name = null;
        if (targetQq != 0L) {
            String boundName = whitelistService.boundNameOf(targetQq);
            if (boundName == null) {
                reply(msg, String.format(rand(PI_FAIL_TARGET), "这位 QQ 玩家"));
                return;
            }
            name = boundName;
        } else if (args != null && !args.isEmpty()) {
            name = args.get(0).trim();
        }
        if (name == null || name.isEmpty()) {
            reply(msg, rand(PI_FAIL_NO_AT));
            return;
        }

        final boolean adminFree = config.piFreeForAdmin && config.isAdmin(qq);
        if (!adminFree && !wallet.canAfford(qq, PlayerWallet.PI_COST)) {
            reply(msg, String.format(rand(PI_FAIL_POOR), wallet.coins(qq)));
            return;
        }
        final String target = name;

        // 在线检查与闪电执行必须发生在服务器主线程
        Consumer<String> replyC = replyTo(msg);
        onMainThread(() -> {
            // OP 判断要读在线玩家，所以也放在主线程里做
            final boolean free = adminFree || (config.piFreeForAdmin && isOpPlayer(qq));
            ServerPlayer targetPlayer = server.getPlayerList().getPlayerByName(target);
            if (targetPlayer == null) {
                replyC.accept(String.format(rand(PI_FAIL_TARGET), target));
                return;
            }
            // 复核一次：免单时不花钱，也就不需要复核余额
            if (!free && !wallet.spend(qq, PlayerWallet.PI_COST)) {
                replyC.accept(String.format(rand(PI_FAIL_POOR), wallet.coins(qq)));
                return;
            }
            try {
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),
                        "execute at " + target + " run summon lightning_bolt");
            } catch (Exception e) {
                LOGGER.error("[QQBridge] 召唤闪电失败", e);
            }
            replyC.accept("⚡ " + String.format(rand(PI_OK), target)
                    + (free ? "" : "\n已消耗 50 硬币，剩余 " + wallet.coins(qq)));
        });
    }

    /**
     * "钓鱼"：在 QQ 里发游戏内管理员指令（{@code /op}、{@code /gamemode creative} 之类）。
     * <p>
     * 回应规则：
     * <ul>
     *   <li>硬币 ≥ 1000 → <b>真的扣掉 1000</b>，然后回"权限不足，且不支持退款"</li>
     *   <li>硬币不够 → 告诉他这个命令要 1000 硬币、现在有多少、还差多少</li>
     *   <li>管理员（adminQQs）→ 不扣钱，只提示去游戏内/控制台用</li>
     * </ul>
     */
    private void handleFakeAdmin(QMessage msg, String rawCmd) {
        String cmdName = rawCmd == null ? "" : rawCmd.trim();
        String p = config.commandPrefix;

        if (config.isAdmin(msg.userId)) {
            reply(msg, "【管理员提示】" + p + cmdName + " 是游戏内指令，QQ 里管不了。\n"
                    + "请到游戏里或服务器控制台执行。");
            return;
        }

        long qq = msg.userId;
        int have = wallet.coins(qq);

        if (have >= FAKE_CMD_COST) {
            // 真扣钱 —— 这就是"钓鱼"的核心
            wallet.spend(qq, FAKE_CMD_COST);
            reply(msg, "该命令需要 " + FAKE_CMD_COST + " 硬币\n"
                    + "已扣除 " + FAKE_CMD_COST + " 硬币，剩余 " + wallet.coins(qq) + " 硬币\n"
                    + "权限不足，不支持七天无理由退款");
            LOGGER.info("[QQBridge] 钓鱼命令命中：QQ {} 执行 {} 被扣 {} 硬币", qq, cmdName, FAKE_CMD_COST);
            return;
        }

        int gap = FAKE_CMD_COST - have;
        reply(msg, "该命令需要 " + FAKE_CMD_COST + " 硬币\n"
                + "你当前有 " + have + " 硬币，还差 " + gap + " 个\n"
                + "发送 " + p + "签到 可以赚硬币");
    }

    /**
     * {@code /设置清怪 20分钟} / {@code /设置清掉落物 5分钟} —— 运行时改清理间隔（仅管理员）。
     * <p>
     * 改完立刻生效（不用重启服务器）：内存里的配置改了、计时器重置、并写回 `config/qqbridge.json`。
     * 数字后面带「分钟」「分」都能识别；清怪填 0 = 停止自动清怪。
     */
    private void handleSetInterval(QMessage msg, List<String> args, boolean mob) {
        String p = config.commandPrefix;
        String usage = mob
                ? p + "设置清怪 20分钟 —— 改敌对生物清理间隔，填 0 停止自动清理"
                : p + "设置清掉落物 5分钟 —— 改掉落物清理间隔";

        if (!config.isAdmin(msg.userId)) {
            reply(msg, "该命令仅管理员可用。");
            return;
        }
        if (args == null || args.isEmpty()) {
            reply(msg, "用法：" + usage);
            return;
        }

        String raw = args.get(0).trim()
                .replace("分钟", "").replace("分", "")
                .replace("min", "").replace("MIN", "")
                .replace("Min", "").trim();
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            reply(msg, "数字看不懂：" + args.get(0) + "\n用法：" + usage);
            return;
        }

        if (mob) {
            if (value < 0) {
                value = 0;
            }
            value = Math.min(value, 1440);
            config.sweepMobIntervalMinutes = value;
        } else {
            if (value < 1) {
                value = 1;
            }
            value = Math.min(value, 1440);
            config.sweepItemIntervalMinutes = value;
        }

        config.save();                 // 落盘，重启后仍然是新值
        SweepService.applyIntervalChange();  // 计时器归零，立刻按新间隔走

        String what = mob ? "敌对生物" : "掉落物";
        String detail = mob
                ? (value == 0 ? "已停止自动清理敌对生物" : "敌对生物改为每 " + value + " 分钟清理一次")
                : "掉落物改为每 " + value + " 分钟清理一次";
        reply(msg, "✅ 已修改：" + detail + "\n立即生效，无需重启服务器");
        LOGGER.info("[QQBridge] {} 把{}清理间隔改为 {} 分钟", msg.userId, what, value);

        // 游戏内也播报一声，免得玩家莫名其妙
        try {
            String tip = value == 0
                    ? "【管理员】已关闭自动清理敌对生物"
                    : "【管理员】" + what + "清理间隔已调整为 " + value + " 分钟";
            server.getPlayerList().broadcastSystemMessage(
                    net.minecraft.network.chat.Component.literal("§e" + tip), false);
        } catch (Exception ignored) {
            // 播报失败不影响命令结果
        }
    }

    /**
     * 发命令的这个 QQ，在游戏里绑定的角色是不是 OP（权限等级 2）。
     * <p>
     * ⚠️ 会读在线玩家表，<b>必须在服务器主线程调用</b>。
     */
    private boolean isOpPlayer(long qq) {
        try {
            String bound = whitelistService.boundNameOf(qq);
            if (bound == null) {
                return false;
            }
            ServerPlayer p = server.getPlayerList().getPlayerByName(bound);
            return p != null && p.hasPermissions(2);
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 判断 OP 失败: {}", e.toString());
            return false;
        }
    }

    /** 去掉 @ 段带来的占位参数（"[at]"、"[image]" 等），剩下的才是真正的位置参数 */
    private static List<String> nonAt(List<String> args) {
        List<String> out = new ArrayList<>();
        if (args == null) {
            return out;
        }
        for (String a : args) {
            if (a == null || a.isBlank()) {
                continue;
            }
            String t = a.trim();
            // @ 段占位符、其他消息段占位符（[image]/[face] 等）、手打的 @昵称
            if (t.equals("[at]") || t.startsWith("@")) {
                continue;
            }
            if (t.startsWith("[") && t.endsWith("]")) {
                continue;
            }
            out.add(a);
        }
        return out;
    }

    /** /转账 @某人 金额 */
    private void handleTransfer(QMessage msg, List<String> args) {
        List<String> rest = nonAt(args);
        if (rest.isEmpty()) {
            reply(msg, "格式：/转账 @某人 金额");
            return;
        }
        long target = 0L;
        for (Long at : msg.atQqs) {
            if (at != null && at > 0 && at != msg.selfId) {
                target = at;
                break;
            }
        }
        if (target <= 0) {
            reply(msg, "要点名一个人：/转账 @某人 金额");
            return;
        }
        int amount;
        try {
            amount = (int) Math.round(Double.parseDouble(rest.get(0).trim().replace(",", "")));
        } catch (Exception e) {
            reply(msg, "金额要是数字，比如 20 或 20.5。");
            return;
        }
        if (amount <= 0 || amount > 100000) {
            reply(msg, "金额要在 1~100000 之间。");
            return;
        }
        if (target == msg.userId) {
            reply(msg, "不能给自己转账。");
            return;
        }
        if (!wallet.transfer(msg.userId, target, amount)) {
            reply(msg, "余额不足，当前 " + wallet.coins(msg.userId) + " 币。");
            return;
        }
        reply(msg, "已转 " + amount + " 币\n你的余额：" + wallet.coins(msg.userId)
                + "  对方余额：" + wallet.coins(target));
    }

    /** /发红包 金额 个数（60 分钟有效） */
    private void handleRedPacket(QMessage msg, List<String> args) {
        if (!msg.isGroup()) {
            reply(msg, "红包只能在群里发。");
            return;
        }
        EconomyService eco = EconomyService.get();
        if (eco == null) {
            reply(msg, "红包服务未就绪。");
            return;
        }
        List<String> rest = nonAt(args);
        if (rest.size() < 2) {
            reply(msg, "格式：/发红包 金额 个数\n例：/发红包 500 5");
            return;
        }
        reply(msg, eco.red().create(msg.groupId, msg.userId, rest.get(0), rest.get(1)));
    }

    /** /抢 */
    private void handleGrab(QMessage msg) {
        if (!msg.isGroup()) {
            reply(msg, "红包只能在群里抢。");
            return;
        }
        EconomyService eco = EconomyService.get();
        if (eco == null) {
            reply(msg, "红包服务未就绪。");
            return;
        }
        bufferGrab(msg, eco.red().grab(msg.groupId, msg.userId));
    }

    /** /移动记录 [条数]：查看最近的异常移动（仅管理员）。 */
    private void handleMoveLog(QMessage msg, List<String> args) {
        if (!config.isAdmin(msg.userId)) {
            reply(msg, "该命令仅管理员可用。");
            return;
        }
        int n = 10;
        if (args != null && !args.isEmpty()) {
            try {
                n = Math.max(1, Math.min(50, Integer.parseInt(args.get(0).trim())));
            } catch (NumberFormatException ignored) {
            }
        }
        reply(msg, com.qqbridge.service.MovementWatch.formatRecentDetailed(n));
    }
    private void reply(QMessage msg, String text) {
        OneBotClient c = client;
        if (c == null || text == null || text.isEmpty()) {
            return;
        }
        if (msg.isGroup()) {
            c.sendGroupMessage(msg.groupId, text);
        } else if (msg.isPrivate()) {
            c.sendPrivateMessage(msg.userId, text);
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

    private boolean contains(List<String> list, String lowerKey, String raw) {
        for (String s : list) {
            if (s.equalsIgnoreCase(raw) || s.toLowerCase(Locale.ROOT).equals(lowerKey)) {
                return true;
            }
        }
        return false;
    }

    private String rand(List<String> pool) {
        return pool.get(Math.abs(random.nextInt()) % pool.size());
    }

    private String helpText(QMessage msg) {
        String p = config.commandPrefix;
        StringBuilder sb = new StringBuilder("【QQBridge 命令】\n");
        sb.append(p).append("白名单 玩家名 —— 申请\n");
        sb.append(p).append("移除白名单 玩家名\n");
        sb.append(p).append("清档 玩家名 —— 删除角色数据\n");
        sb.append(p).append("签到 —— 每日硬币\n");
        sb.append(p).append("余额 —— 查硬币，可加 @某人\n");
        sb.append(p).append("转账 @某人 金额 —— 把硬币转给别人\n");
        sb.append(p).append("发红包 金额 个数 —— 60 分钟内有效\n");
        sb.append(p).append("抢 —— 抢本群红包\n");
        sb.append(p).append("劈 @某人\n");
        sb.append(p).append("状态 —— 服务器状态和在线玩家\n");

        if (config.isAdmin(msg.userId)) {
            sb.append(p).append("重启服务器\n");
            sb.append(p).append("设置清怪 20分钟 —— 敌对生物清理间隔，0 停止\n");
            sb.append(p).append("设置清掉落物 5分钟 —— 掉落物清理间隔\n");
            sb.append(p).append("ban 玩家名\n");
            sb.append(p).append("ban-ip IP或玩家名\n");
            sb.append(p).append("封禁物品 物品ID\n");
            sb.append(p).append("解禁物品 物品ID\n");
            sb.append(p).append("封禁物品列表\n");
            sb.append(p).append("删除区块 区块X 区块Z\n");
            sb.append(p).append("后台 <命令> —— 在服务端控制台执行\n");
            sb.append(p).append("移动记录 条数");
        }
        return sb.toString();
    }
    /** /后台 <命令>[;命令2;...] —— 仅管理员：在服务端控制台执行（多条用分号分隔）。 */
    private void handleConsole(QMessage msg, List<String> args) {
        if (!config.isAdmin(msg.userId)) {
            reply(msg, "只有管理员能用。");
            return;
        }
        if (args == null || args.isEmpty()) {
            replyAt(msg, "用法：" + config.commandPrefix + "后台 <命令>，多条用 ; 分隔\n例：/后台 gamerule disableRaids true; weather clear");
            return;
        }
        if (server == null) {
            reply(msg, "服务器还没启动完。");
            return;
        }
        String script = String.join(" ", args).trim();
        String[] parts = script.split(";");
        final List<String> cmds = new ArrayList<>();
        for (String p : parts) {
            String c = p.trim();
            if (c.startsWith("/")) {
                c = c.substring(1);
            }
            if (!c.isEmpty()) {
                cmds.add(c);
            }
        }
        if (cmds.isEmpty()) {
            reply(msg, "没有可执行的命令。");
            return;
        }
        if (cmds.size() > 20) {
            reply(msg, "一次最多 20 条命令。");
            return;
        }
        // 命令必须在服务器线程执行
        server.execute(() -> {
            int ok = 0;
            List<String> failed = new ArrayList<>();
            for (String c : cmds) {
                try {
                    server.getCommands().performPrefixedCommand(
                            server.createCommandSourceStack().withPermission(4), c);
                    ok++;
                } catch (Exception e) {
                    failed.add(c);
                    LOGGER.warn("[QQBridge] 后台执行失败: {} -> {}", c, e.toString());
                }
            }
            final int okCount = ok;
            StringBuilder sb = new StringBuilder("已执行 ").append(okCount).append(" 条命令");
            if (!failed.isEmpty()) {
                sb.append("，失败 ").append(failed.size()).append(" 条：").append(String.join("、", failed));
            }
            replyAt(msg, sb.toString());
        });
    }

    /** /清档 <玩家名> —— 只能删自己绑定的账号；管理员和游戏 OP 例外。 */
    private void handleWipePlayer(QMessage msg, List<String> args) {
        if (args == null || args.isEmpty()) {
            replyAt(msg, "用法：" + config.commandPrefix + "清档 <玩家名>");
            return;
        }
        if (server == null) {
            reply(msg, "服务器还没启动完。");
            return;
        }
        final String name = args.get(0).trim();
        final long qq = msg.userId;
        server.execute(() -> {
            boolean privileged = config.isAdmin(qq) || isOpPlayer(qq);
            if (!privileged) {
                String bound = whitelistService.boundNameOf(qq);
                if (bound == null || bound.isBlank()) {
                    replyAt(msg, "你还没有绑定账号，不能清档。");
                    return;
                }
                if (!bound.equalsIgnoreCase(name)) {
                    replyAt(msg, "只能清档自己绑定的账号 " + bound + "。");
                    return;
                }
            }
            pendingWipe.put(qq, new String[]{name, String.valueOf(System.currentTimeMillis() + 60_000L)});
            replyAt(msg, "要清档 " + name + " 吗？你的角色数据将无法恢复，如确认请输入 " + config.commandPrefix + "确认清档");
        });
    }

    /** /确认清档 —— 执行上一步的 /清档（60 秒内有效）。 */
    private void handleConfirmWipe(QMessage msg) {
        String[] pend = pendingWipe.remove(msg.userId);
        if (pend == null || System.currentTimeMillis() > Long.parseLong(pend[1])) {
            replyAt(msg, "没有待确认的清档，或已超过 60 秒。");
            return;
        }
        if (server == null) {
            reply(msg, "服务器还没启动完。");
            return;
        }
        final String name = pend[0];
        server.execute(() -> {
            ServerPlayer online = server.getPlayerList().getPlayerByName(name);
            if (online != null) {
                replyAt(msg, "玩家 " + name + " 在线，先让他下线再清档。");
                return;
            }
            java.util.UUID uuid = null;
            try {
                var opt = server.getProfileCache().get(name);
                if (opt.isPresent()) {
                    uuid = opt.get().getId();
                }
            } catch (Throwable ignored) {
            }
            if (uuid == null) {
                uuid = java.util.UUID.nameUUIDFromBytes(
                        ("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            java.nio.file.Path worldDir = server.getWorldPath(
                    net.minecraft.world.level.storage.LevelResource.LEVEL_DATA_FILE).getParent();
            String id = uuid.toString();
            int removed = 0;
            removed += deleteIfExists(worldDir.resolve("playerdata").resolve(id + ".dat"));
            removed += deleteIfExists(worldDir.resolve("playerdata").resolve(id + ".dat_old"));
            removed += deleteIfExists(worldDir.resolve("stats").resolve(id + ".json"));
            removed += deleteIfExists(worldDir.resolve("advancements").resolve(id + ".json"));
            if (removed == 0) {
                replyAt(msg, "没找到 " + name + " 的存档数据，可能他从没进过服或名字不对。");
            } else {
                replyAt(msg, "已删除 " + name + " 的玩家数据，共 " + removed + " 个文件。他下次进服会是全新角色。");
                LOGGER.info("[QQBridge] 清档: {} ({}) 删除 {} 个文件", name, id, removed);
            }
        });
    }

    private static int deleteIfExists(java.nio.file.Path p) {
        try {
            return java.nio.file.Files.deleteIfExists(p) ? 1 : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 供异步服务回执的消费者。 */
    public Consumer<String> replyTo(QMessage msg) {
        return text -> reply(msg, text);
    }

    /** 供异步服务回执的消费者（群里会 @ 触发者）。 */
    public Consumer<String> replyAtTo(QMessage msg) {
        return text -> replyAt(msg, text);
    }

    /** 在群里回复并 @ 触发者；私聊就普通回复。 */
    private void replyAt(QMessage msg, String text) {
        OneBotClient c = client;
        if (c == null || text == null || text.isEmpty()) {
            return;
        }
        if (msg.isGroup()) {
            c.sendGroupAtMessage(msg.groupId, msg.userId, " " + text);
        } else if (msg.isPrivate()) {
            c.sendPrivateMessage(msg.userId, text);
        }
    }

}
