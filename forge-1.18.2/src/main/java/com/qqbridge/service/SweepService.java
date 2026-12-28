package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.QQBridgeMod;
import com.qqbridge.config.ModConfig;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 自动清理（回收站）：<b>掉落物</b>和<b>敌对生物</b>各有一套独立计时器，
 * 到点分别清理、分别播报。
 * <p>
 * 默认间隔：掉落物 3 分钟、敌对生物 6 分钟（{@code sweepItemIntervalMinutes} /
 * {@code sweepMobIntervalMinutes}）。清掉的掉落物进 {@link SherryBag}（回收站），
 * 玩家用 {@code /回收站} 翻页取回；怪物不掉东西、不进口袋。
 * <p>
 * 实现要点：
 * <ul>
 *   <li>用 {@link TickEvent.ServerTickEvent} 的 END 阶段 + tick 计数（20 tick = 1 秒）驱动，
 *       <b>不新开线程</b> —— 要动实体，必须在服务器主线程上跑。</li>
 *   <li>清怪用 {@code discard()} 而不是 {@code kill()}：不触发死亡掉落，免得刚清完又爆一地、
 *       被下一轮接着吃。</li>
 *   <li>掉落物清理前会作废上一轮的回收站；生物清理不动回收站。</li>
 *   <li><b>Boss 保护</b>：自动跳过有原版血条（{@code ServerBossEvent}）的生物，
 *       另外 {@code sweepKeepEntities} 里写死的 ID/命名空间也一律不清。
 *       灾变那类自己画血条的 mod boss 自动识别抓不到，要用这个名单兜。</li>
 *   <li><b>多段实体</b>（末影龙）：头/身/尾/翼是独立实体，一起清掉，避免留下无头尸体。</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = QQBridgeMod.MOD_ID)
public class SweepService {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 1 秒 = 20 tick */
    private static final int TICKS_PER_SECOND = 20;

    /** 清理种类 */
    public enum Kind {
        /** 只清掉落物 */
        ITEM("掉落物"),
        /** 只清敌对生物 */
        MOB("敌对生物"),
        /** 两个都清（手动 /扫地 用） */
        BOTH("掉落物和敌对生物");

        public final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    /** 服务器实例（start 之后才有值） */
    private static volatile MinecraftServer server;

    /** 掉落物计时器：已经过去多少 tick */
    private static int itemTicks;
    /** 敌对生物计时器：已经过去多少 tick */
    private static int mobTicks;
    /** 掉落物这一轮已经播报过的提醒时间点（秒） */
    private static final Set<Integer> itemWarned = new HashSet<>();
    /** 敌对生物这一轮已经播报过的提醒时间点（秒） */
    private static final Set<Integer> mobWarned = new HashSet<>();

    /**
     * "两边算同一时刻"的容差：
     * <p>
     * 两个计时器是<b>各自独立 tick</b> 的，所以掉落物 3 分钟和生物 6 分钟到点时，
     * 实际不会在同 1 tick 触发（可能差 1~2 tick）。差这么点也要当"一起"，否则玩家会看到
     * "还剩 1 秒清掉落物" 和 "还剩 1 秒清生物" 两条几乎一样的提示，以及两条几乎同时的播报。
     */
    private static final long MERGE_TOLERANCE_MS = 3000L;

    /** 提醒合并的容差（秒）：两边剩余秒数差 ≤ 这个值就合并成一条 */
    private static final long MERGE_TOLERANCE_SEC = 1L;

    /** 上一轮两方各自到点的时间（毫秒），用来判断"是不是刚好一起" */
    private static long lastItemFireAt;
    /** 同上（生物） */
    private static long lastMobFireAt;
    /** 合并播报已经欠着一次：另一方到点时直接并进去，不再单独播 */
    private static boolean mergedPending;

    /**
     * 计时器的锁：{@link #tick} 和手动清理后的"归零"（{@link #resetTimer}）共用一把，
     * 免得两边同时改计数。两边其实都在主线程跑，这里只作兜底。
     */
    private static final Object TIMER_LOCK = new Object();

    /** Boss 检测的反射缓存：实体类 → 是否算 boss（按类缓存，避免每 tick 反射） */
    private static final Map<Class<?>, Boolean> BOSS_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 【硬编码】原版 boss 永远不清 —— 不靠反射猜，直接用实体 ID 判断。
     * <p>
     * 这三个是 Minecraft 原版仅有的 boss：末影龙、凋灵、监守者。
     * 以前只看反射（有没有 {@code ServerBossEvent} 字段），万一某个版本的字段名变了、
     * 或者反射被挡，就会把真正的 boss 清掉 —— 这种低级事故不该发生。
     */
    private static final Set<String> VANILLA_BOSS_IDS = Set.of(
            "minecraft:ender_dragon",
            "minecraft:wither",
            "minecraft:warden"
    );

    private SweepService() {
    }

    /** 服务器完全启动后挂上（由 {@link SherryEvents} 调用）。 */
    public static void start(MinecraftServer srv) {
        server = srv;
        resetTimer(Kind.BOTH);
        ModConfig cfg = config();
        if (cfg != null && cfg.sweepEnabled) {
            int mob = mobInterval(cfg);
            LOGGER.info("[QQBridge] 回收站已上岗：掉落物每 {} 分钟、敌对生物{}，提前 {} 秒提醒，回收站 {} 页",
                    itemInterval(cfg),
                    mob > 0 ? ("每 " + mob + " 分钟") : "【不清理】",
                    cfg.sweepWarnSeconds, cfg.sweepBagPages);
        } else {
            LOGGER.info("[QQBridge] 回收站未启用（sweepEnabled = false），不会清理掉落物与怪物");
        }
    }

    /** 服务器停止时调用，丢掉服务器引用。 */
    public static void stop() {
        server = null;
        resetTimer(Kind.BOTH);
    }

    /** 当前配置（可能为 null：服务器还没启动完）。 */
    private static ModConfig config() {
        QQBridgeMod mod = QQBridgeMod.instance();
        return mod == null ? null : mod.config();
    }

    /**
     * 配置体检：把"明显写错/会让人困惑"的情况在启动日志里喊出来，但不改配置。
     * <p>
     * 目的是省排查时间：例如把掉落物间隔填成 0（代码会兜成 3 分钟）、
     * 或者提前播报秒数比间隔还长（永远播不出来）这类，光看配置文件是看不出来的。
     */
    public static void validate(ModConfig cfg) {
        if (cfg == null || !cfg.sweepEnabled) {
            return;
        }
        Integer item = cfg.sweepItemIntervalMinutes;
        Integer mob = cfg.sweepMobIntervalMinutes;
        if (item == null || item <= 0) {
            LOGGER.warn("[QQBridge] sweepItemIntervalMinutes={} 不合法，已按 3 分钟处理", item);
        }
        if (mob != null && mob < 0) {
            LOGGER.warn("[QQBridge] sweepMobIntervalMinutes={} 不合法，已按 6 分钟处理", mob);
        }
        if (mob != null && mob == 0) {
            LOGGER.info("[QQBridge] sweepMobIntervalMinutes=0：敌对生物不会被自动清理（只清掉落物）");
        }
        if (item != null && item > 0 && cfg.sweepWarnSeconds != null) {
            for (Integer sec : cfg.sweepWarnSeconds) {
                if (sec != null && sec >= item * 60) {
                    LOGGER.warn("[QQBridge] 提前播报 {} 秒 ≥ 掉落物清理间隔 {} 分钟，这条提醒永远不会播出来",
                            sec, item);
                }
            }
        }
        // 两边文案写成一样的话，玩家会分不清"要清的是掉落物还是生物"
        if (cfg.sweepDoneMessage != null && cfg.sweepDoneMessage.equals(cfg.sweepDoneMessageMob)) {
            LOGGER.warn("[QQBridge] sweepDoneMessage 和 sweepDoneMessageMob 内容相同，玩家将无法区分是哪一轮清理");
        }
        if (cfg.sweepWarnMessage != null && cfg.sweepWarnMessage.equals(cfg.sweepWarnMessageMob)) {
            LOGGER.warn("[QQBridge] sweepWarnMessage 和 sweepWarnMessageMob 内容相同，玩家将无法区分要清的是掉落物还是生物");
        }
    }

    // ==================== 计时器 ====================

    /** 掉落物清理间隔（分钟，至少 1） */
    private static int itemInterval(ModConfig cfg) {
        Integer v = cfg.sweepItemIntervalMinutes;
        return v == null || v <= 0 ? 3 : v;
    }

    /** 敌对生物清理间隔（分钟）；<= 0 表示永不清生物 */
    private static int mobInterval(ModConfig cfg) {
        Integer v = cfg.sweepMobIntervalMinutes;
        return v == null ? 6 : v;
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        // 只处理 END 阶段：此时这一 tick 的世界/实体都已经处理完
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        MinecraftServer srv = server;
        if (srv == null) {
            return;
        }
        // 主线程心跳：给 /状态 和 /重启 判断"服务器是不是卡死了"用（必须在 enabled 判断之前）
        try {
            ServerHealth.onTick(srv.getPlayerList().getPlayers().size());
        } catch (Exception ignored) {
            // 心跳失败不影响清理
        }
        ModConfig cfg = config();
        if (cfg == null || !cfg.sweepEnabled) {
            return;
        }
        try {
            tick(srv, cfg);
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 回收站清理时出错: {}", e.toString(), e);
        }
    }

    /** 每 tick 数一次：两套计时器各自到点提醒、到点开饭；两边撞在一起时合并成一条播报。 */
    private static void tick(MinecraftServer srv, ModConfig cfg) {
        synchronized (TIMER_LOCK) {
            // 用 long 算，避免配置写得很大时 int 溢出导致"每 tick 都开饭"
            long itemIntervalTicks = Math.max(1, itemInterval(cfg)) * 60L * TICKS_PER_SECOND;
            long mobIntervalTicks = mobInterval(cfg) > 0 ? mobInterval(cfg) * 60L * TICKS_PER_SECOND : 0L;

            // ---- 1) 推进两个计时器 ----
            itemTicks++;
            if (mobIntervalTicks > 0) {
                mobTicks++;
            }
            boolean itemFire = itemTicks >= itemIntervalTicks;
            boolean mobFire = mobIntervalTicks > 0 && mobTicks >= mobIntervalTicks;

            // ---- 2) 提醒（提前 N 秒）：两边剩余时间差 ≤ 容差就合并成一条 ----
            long itemRemain = itemFire ? -1 : remainSec(itemTicks, itemIntervalTicks);
            long mobRemain = mobFire || mobIntervalTicks <= 0 ? -1 : remainSec(mobTicks, mobIntervalTicks);
            boolean itemDueWarn = itemRemain >= 0 && shouldWarn(cfg, Kind.ITEM, itemRemain);
            boolean mobDueWarn = mobRemain >= 0 && shouldWarn(cfg, Kind.MOB, mobRemain);
            if (itemDueWarn && mobDueWarn && Math.abs(itemRemain - mobRemain) <= MERGE_TOLERANCE_SEC) {
                markWarned(Kind.ITEM, itemRemain);
                markWarned(Kind.MOB, mobRemain);
                broadcast(srv, formatWarn(cfg.sweepWarnMessageBoth, (int) itemRemain, Kind.BOTH));
            } else {
                if (itemDueWarn) {
                    markWarned(Kind.ITEM, itemRemain);
                    broadcast(srv, formatWarn(cfg.sweepWarnMessage, (int) itemRemain, Kind.ITEM));
                }
                if (mobDueWarn) {
                    markWarned(Kind.MOB, mobRemain);
                    broadcast(srv, formatWarn(cfg.sweepWarnMessageMob, (int) mobRemain, Kind.MOB));
                }
            }

            // ---- 3) 到点清理 ----
            if (!itemFire && !mobFire) {
                return;
            }
            boolean merge = itemFire && mobFire;
            if (!merge) {
                // 单边到点：看另一边是不是"刚刚（容差内）也到点过"，是就并成一条
                long now = System.currentTimeMillis();
                if (itemFire) {
                    merge = mergedPending || now - lastMobFireAt <= MERGE_TOLERANCE_MS;
                } else {
                    merge = mergedPending || now - lastItemFireAt <= MERGE_TOLERANCE_MS;
                }
            }
            if (merge) {
                // 两边都会重来：清一次、播一条合并结果
                itemTicks = 0;
                mobTicks = 0;
                itemWarned.clear();
                mobWarned.clear();
                mergedPending = false;
                long now = System.currentTimeMillis();
                lastItemFireAt = now;
                lastMobFireAt = now;
                sweep(srv, cfg, Kind.BOTH, true);
            } else if (itemFire) {
                itemTicks = 0;
                itemWarned.clear();
                // 生物可能马上就跟着到点（1~2 tick 后）→ 让它走"单边"播报，
                // 不设 mergedPending（否则两边各播一次合并文案）
                mergedPending = false;
                lastItemFireAt = System.currentTimeMillis();
                sweep(srv, cfg, Kind.ITEM, false);
            } else {
                mobTicks = 0;
                mobWarned.clear();
                mergedPending = false;
                lastMobFireAt = System.currentTimeMillis();
                sweep(srv, cfg, Kind.MOB, false);
            }
        }
    }

    /** 距离到点还有几秒（只在整秒那 tick 有意义，其它时候返回 -1）。 */
    private static long remainSec(int elapsed, long intervalTicks) {
        if (elapsed % TICKS_PER_SECOND != 0 || elapsed >= intervalTicks) {
            return -1;
        }
        return (intervalTicks - elapsed) / TICKS_PER_SECOND;
    }

    /** 这一 tick 该不该在 remainSec 这个时间点播报（还没播过，且已经踩到配置的提醒点）。 */
    private static boolean shouldWarn(ModConfig cfg, Kind kind, long remainSec) {
        List<Integer> warn = cfg.sweepWarnSeconds;
        if (warn == null || warn.isEmpty() || remainSec < 0) {
            return false;
        }
        Set<Integer> warned = kind == Kind.ITEM ? itemWarned : mobWarned;
        for (Integer sec : warn) {
            if (sec != null && remainSec <= sec && !warned.contains(sec)) {
                return true;
            }
        }
        return false;
    }

    /** 标记某一方"这些提醒点已经播过了"。 */
    private static void markWarned(Kind kind, long remainSec) {
        ModConfig cfg = config();
        if (cfg == null || cfg.sweepWarnSeconds == null || remainSec < 0) {
            return;
        }
        Set<Integer> warned = kind == Kind.ITEM ? itemWarned : mobWarned;
        for (Integer sec : cfg.sweepWarnSeconds) {
            if (sec != null && remainSec <= sec) {
                warned.add(sec);
            }
        }
    }

    /**
     * 手动清理后的"归零"：手动 {@code /扫地} 也算一次清理。
     * <p>
     * 把对应计时器的进度清零、已播报的提醒点清空，于是下一次自动清理从<b>这一刻</b>起
     * 重新数完整间隔，提前 60/30 秒的提醒也重新生效。
     */
    private static void resetTimer(Kind kind) {
        synchronized (TIMER_LOCK) {
            if (kind == Kind.ITEM || kind == Kind.BOTH) {
                itemTicks = 0;
                itemWarned.clear();
            }
            if (kind == Kind.MOB || kind == Kind.BOTH) {
                mobTicks = 0;
                mobWarned.clear();
            }
        }
    }

    /**
     * 管理员在群里改了清理间隔之后的处理：两套计时器归零，让新间隔<b>立刻生效</b>（不用重启服务器）。
     */
    public static void applyIntervalChange() {
        resetTimer(Kind.BOTH);
        ModConfig cfg = config();
        if (cfg != null) {
            int mob = mobInterval(cfg);
            LOGGER.info("[QQBridge] 清理间隔已更新：掉落物每 {} 分钟、敌对生物{}",
                    itemInterval(cfg), mob > 0 ? ("每 " + mob + " 分钟") : "【不清理】");
        }
    }

    /**
     * 把提醒文案里的占位符换成实际剩余时间。
     * <p>
     * 默认文案是 {@code "还有 {分钟} {秒} 将要清除掉落物"}，{@code {分钟} = N 分钟}、
     * {@code {秒} = M 秒}（例如剩 60 秒 → "还有 1 分钟 0 秒 将要清除掉落物"）。
     * 兼容老配置/手写模板：如果模板里没写 {@code {秒}}，就把秒数接在分钟后面。
     */
    private static String formatWarn(String template, int remainSec, Kind kind) {
        if (template == null || template.isBlank()) {
            return "还有 " + (remainSec / 60) + " 分钟 " + (remainSec % 60) + " 秒 将要清除" + kind.label;
        }
        String minute = (remainSec / 60) + " 分钟";
        String second = (remainSec % 60) + " 秒";
        if (template.contains("{秒}")) {
            return template.replace("{分钟}", minute).replace("{秒}", second);
        }
        return template.replace("{分钟}", minute + " " + second);
    }

    /** 全服播报（不用 chat 事件）。 */
    private static void broadcast(MinecraftServer srv, String text) {
        com.qqbridge.service.Compat.broadcast(srv, new net.minecraft.network.chat.TextComponent(text));
    }

    /**
     * 把文案里<b>跟这次清理无关</b>的那一句裁掉。
     * <p>
     * 场景：单独清掉落物时，如果用户把文案写成
     * {@code "这次一共清理了 {掉落物} 个掉落物和 {怪物} 个敌对生物"}，
     * 那么 {@code {怪物}} 那半句永远是 0，念出来很怪。
     * <p>
     * 做法<b>按整句</b>（。！？；）判断：哪一句含 {@code excludedTag} 就把整句去掉，
     * 剩下的重新拼起来；如果全被去掉了，就退回一句通用的。
     * 这样既不会切出"和 。"这种残句，也不会把 {@code {指令}} 这类有用信息误删。
     */
    static String dropUnrelated(String text, String excludedTag) {
        if (text == null || text.isBlank() || excludedTag == null || !text.contains(excludedTag)) {
            return text;
        }
        // 先按句（。！？；换行）切，再在句子内部按逗号切段：
        // 只删"含无关占位符"的那一段，句子里其它段保留（否则"…；如有失物…"会被整句删掉）
        java.util.regex.Matcher sentenceMatcher = java.util.regex.Pattern
                .compile("[^。！？；\\n]+[。！？；\\n]?")
                .matcher(text);
        StringBuilder out = new StringBuilder();
        while (sentenceMatcher.find()) {
            String sentence = sentenceMatcher.group();
            if (!sentence.contains(excludedTag)) {
                out.append(sentence).append('\n');
                continue;
            }
            String kept = dropClauses(sentence, excludedTag);
            if (!kept.isBlank()) {
                out.append(kept).append('\n');
            }
        }
        String result = out.toString().replaceAll("\\n+$", "").trim();
        if (result.isEmpty() || result.chars().noneMatch(Character::isLetterOrDigit)) {
            // 全裁没了（或只剩标点）：退回一句通用的
            return "（本次清理已完成）";
        }
        return result;
    }

    /**
     * 句内按逗号切段，删掉含 {@code excludedTag} 的那几段，再拼回去（顺带处理多出来的逗号）。
     * <p>
     * 例：{@code "下次清理：掉落物还有 {掉落物分钟} 分钟，敌对生物还有 {生物分钟} 分钟"}
     * 删掉生物那段后 → {@code "下次清理：掉落物还有 {掉落物分钟} 分钟"}。
     */
    private static String dropClauses(String sentence, String excludedTag) {
        String stripped = sentence.stripTrailing();
        // 句末的 。！？； 先摘下来，最后原样接回去
        String tail = "";
        if (!stripped.isEmpty() && "。！？；".indexOf(stripped.charAt(stripped.length() - 1)) >= 0) {
            tail = stripped.substring(stripped.length() - 1);
            stripped = stripped.substring(0, stripped.length() - 1);
        }
        java.util.regex.Matcher clauseMatcher = java.util.regex.Pattern
                .compile("[^，,]+[，,]?")
                .matcher(stripped);
        StringBuilder sb = new StringBuilder();
        while (clauseMatcher.find()) {
            String clause = clauseMatcher.group();
            if (clause.contains(excludedTag)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('，');
            }
            sb.append(clause.replaceAll("[，,]+$", ""));
        }
        String kept = sb.toString().trim();
        if (kept.isEmpty()) {
            return "";
        }
        return kept + tail;
    }

    // ==================== 手动清理 ====================

    /**
     * 手动触发一次<b>完整</b>清理（供 OP 指令 {@code /扫地} 调用）：掉落物 + 敌对生物。
     * <p>
     * 两套计时器都归零，下一次自动清理从现在起重新数。
     */
    public static void sweepNow(MinecraftServer srv) {
        sweepNow(srv, Kind.BOTH);
    }

    /**
     * 手动触发一次清理（可指定只清掉落物 / 只清敌对生物）。
     * <p>
     * 完全按"正常清理"处理：清掉落物时先作废上一轮的回收站，再把这一轮的掉落物收进桶里；
     * 清完照常全服播报结果和"下次还有多久"。对应计时器归零。
     * <p>
     * ⚠️ 会删实体，<b>必须在服务器主线程调用</b>；指令本来就是主线程，直接调即可，
     * <b>不要</b>另开线程。开关（{@code sweepEnabled}）由调用方判断，这里不拦。
     */
    public static void sweepNow(MinecraftServer srv, Kind kind) {
        if (srv == null) {
            return;
        }
        ModConfig cfg = config();
        if (cfg == null) {
            LOGGER.warn("[QQBridge] 手动清理被跳过：配置还没就绪");
            return;
        }
        sweep(srv, cfg, kind);
        // 手动清理也算一次清理：对应计时器的进度归零，下一次自动清理从现在重新数
        resetTimer(kind);
        int item = itemInterval(cfg);
        int mob = mobInterval(cfg);
        LOGGER.info("[QQBridge] 手动清理完成（{}）：自动清理计时已归零，下次掉落物 {} 分钟后、生物 {}",
                kind.label, Math.max(1, item), mob > 0 ? (mob + " 分钟后") : "不清理");
    }

    // ==================== 真正的清理 ====================

    /** 开饭：按 kind 清掉落物和/或敌对生物，并播报结果（分开播报）。 */
    private static void sweep(MinecraftServer srv, ModConfig cfg, Kind kind) {
        sweep(srv, cfg, kind, false);
    }

    /**
     * 开饭：按 kind 清掉落物和/或敌对生物，并播报结果。
     *
     * @param merged true = 掉落物和敌对生物<b>时间撞在一起</b>了，只播一条合并播报
     */
    private static void sweep(MinecraftServer srv, ModConfig cfg, Kind kind, boolean merged) {
        boolean doItems = kind == Kind.ITEM || kind == Kind.BOTH;
        boolean doMobs = kind == Kind.MOB || kind == Kind.BOTH;

        if (doItems) {
            // 顺序很重要：先把上一轮的东西作废，再把这一轮吃到的放进去
            closeOpenBags(srv);
            int lastSlots = SherryBag.size();
            int lastItems = SherryBag.totalCount();
            SherryBag.clear();
            if (lastSlots > 0) {
                LOGGER.info("[QQBridge] 回收站已清空上一轮的 {} 格 / {} 个物品（新一轮开饭）",
                        lastSlots, lastItems);
            }
        }
        if (doMobs) {
            // 生物名录同理：只保留这一轮清到的种类，界面里"生物"页看到的就是刚清掉的
            MobSweepRecord.clear();
        }

        int itemCount = 0;  // 掉落物总个数（所有 stack 的 count 之和）
        int itemStacks = 0; // 掉落物堆数（日志用）
        int mobCount = 0;   // 清掉的怪物数量
        Set<String> excludeNs = excludedNamespaces(cfg);
        Set<String> keepIds = keepEntityIds(cfg);

        for (ServerLevel level : srv.getAllLevels()) {
            // 先收集再动手：避免边遍历实体表边 discard 带来的隐患
            List<Entity> targets = new ArrayList<>();
            Set<Entity> seen = new HashSet<>();
            for (Entity entity : level.getAllEntities()) {
                if (entity == null || entity.isRemoved() || !seen.add(entity)) {
                    continue;
                }
                if (entity instanceof ItemEntity) {
                    if (doItems) {
                        targets.add(entity);
                    }
                } else if (doMobs && entity instanceof Enemy && !(entity instanceof Player)
                        && !shouldKeepMob(entity, cfg, excludeNs, keepIds)) {
                    // 多段实体（末影龙）：把其它段也一起收掉，否则会留下无头尸体
                    if (entity.isMultipartEntity()) {
                        net.minecraftforge.entity.PartEntity<?>[] parts = entity.getParts();
                        if (parts != null) {
                            for (net.minecraftforge.entity.PartEntity<?> part : parts) {
                                if (part != null && seen.add(part)) {
                                    targets.add(part);
                                }
                            }
                        }
                    }
                    targets.add(entity);
                }
            }
            for (Entity entity : targets) {
                if (entity instanceof ItemEntity item) {
                    ItemStack stack = item.getItem();
                    if (stack != null && !stack.isEmpty()) {
                        itemCount += stack.getCount();
                        itemStacks++;
                        // 存一份拷贝进回收站
                        SherryBag.addStack(stack.copy());
                    }
                } else {
                    mobCount++;
                    // 记进"本轮被清的生物名录"：只记种类，界面里用它做成怪物蛋
                    if (entity instanceof Enemy) {
                        MobSweepRecord.record(entity, 1);
                    }
                }
                // 掉落物与怪物都用 discard()：不触发死亡掉落
                entity.discard();
            }
        }

        LOGGER.info("[QQBridge] 回收站清理结束（{}）：清掉 {} 个掉落物（{} 堆）和 {} 个怪蜀黍，"
                        + "回收站现有 {} 格 / {} 个物品；本轮被清生物 {}",
                kind.label, itemCount, itemStacks, mobCount, SherryBag.size(), SherryBag.totalCount(),
                MobSweepRecord.describe());

        // ---- 播报：分开播 or 撞一起就合并成一条 ----
        if (merged) {
            // 时间撞在一起：只播一条合并的
            String done = cfg.sweepDoneMessageBoth;
            if (done == null || done.isBlank()) {
                done = "这次一共清理了 {掉落物} 个物品（{堆数} 堆掉落物）和 {怪物} 个敌对生物，如有失物输入命令 {指令} 查找";
            }
            done = done.replace("{掉落物}", String.valueOf(itemCount))
                    .replace("{堆数}", String.valueOf(itemStacks))
                    .replace("{怪物}", String.valueOf(mobCount))
                    .replace("{指令}", "/回收站、/垃圾桶 或 /trash");
            broadcast(srv, done);

            if (cfg.sweepNextNoticeEnabled) {
                String nextBoth = cfg.sweepNextNoticeBoth;
                if (nextBoth == null || nextBoth.isBlank()) {
                    nextBoth = "下次清理：掉落物还有 {掉落物分钟} 分钟，敌对生物还有 {生物分钟} 分钟";
                }
                nextBoth = nextBoth.replace("{掉落物分钟}", String.valueOf(itemInterval(cfg)))
                        .replace("{生物分钟}", String.valueOf(Math.max(1, mobInterval(cfg))))
                        .replace("{分钟}", String.valueOf(itemInterval(cfg)));
                broadcast(srv, nextBoth);
            }
            return;
        }

        // ---- 掉落物播报（只清掉落物时，文案里跟"怪物"有关的部分自动裁掉）----
        if (doItems) {
            String done = cfg.sweepDoneMessage;
            if (done == null || done.isBlank()) {
                done = "这次一共清理了 {掉落物} 个物品（{堆数} 堆掉落物），如有失物输入命令 {指令} 查找";
            }
            done = dropUnrelated(done, "{怪物}");
            done = done.replace("{掉落物}", String.valueOf(itemCount))
                    .replace("{堆数}", String.valueOf(itemStacks))
                    .replace("{指令}", "/回收站、/垃圾桶 或 /trash");
            if (!done.isBlank()) {
                broadcast(srv, done);
            }

            // ① 结束文案播完，再补一句"下次清理还有多久"。
            if (cfg.sweepNextNoticeEnabled) {
                String next = cfg.sweepNextNotice;
                if (next == null || next.isBlank()) {
                    next = "下次清理掉落物还有 {分钟} 分钟";
                }
                next = dropUnrelated(next, "{生物分钟}").replace("{分钟}", String.valueOf(itemInterval(cfg)));
                if (!next.isBlank()) {
                    broadcast(srv, next);
                }
            }
        }

        // ---- 敌对生物播报（只清生物时，文案里跟"掉落物"有关的部分自动裁掉）----
        if (doMobs) {
            String done = cfg.sweepDoneMessageMob;
            if (done == null || done.isBlank()) {
                done = "这次一共清理了 {怪物} 个敌对生物";
            }
            done = dropUnrelated(done, "{掉落物}");
            done = done.replace("{怪物}", String.valueOf(mobCount));
            if (!done.isBlank()) {
                broadcast(srv, done);
            }

            if (cfg.sweepNextNoticeEnabled) {
                int mob = mobInterval(cfg);
                if (mob > 0) {
                    String next = cfg.sweepNextNoticeMob;
                    if (next == null || next.isBlank()) {
                        next = "下次清理敌对生物还有 {分钟} 分钟";
                    }
                    next = dropUnrelated(next, "{掉落物分钟}").replace("{分钟}", String.valueOf(mob));
                    if (!next.isBlank()) {
                        broadcast(srv, next);
                    }
                }
            }
        }
    }

    /**
     * 这只生物要不要留着（自定义名字 / 已驯服 / 排除的命名空间 / 保护名单 / boss）。
     */
    private static boolean shouldKeepMob(Entity entity, ModConfig cfg, Set<String> excludeNs, Set<String> keepIds) {
        if (cfg.sweepKeepNamed && entity.hasCustomName()) {
            return true;
        }
        if (cfg.sweepKeepTamed && entity instanceof TamableAnimal tameable && tameable.isTame()) {
            return true;
        }
        ResourceLocation id = ForgeRegistries.ENTITIES.getKey(entity.getType());
        if (id == null) {
            return false;
        }
        if (excludeNs.contains(id.getNamespace().toLowerCase(Locale.ROOT))) {
            return true;
        }
        // 保护名单：完整 ID 或命名空间都算命中
        if (keepIds.contains(id.toString().toLowerCase(Locale.ROOT))
                || keepIds.contains(id.getNamespace().toLowerCase(Locale.ROOT))) {
            return true;
        }
        // 玩家在界面里点出来的白名单（「生物」页点蛋加的）
        if (SweepMobWhitelist.contains(id.toString())) {
            return true;
        }
        // 原版 boss 硬保护：末影龙 / 凋灵 / 监守者，永远不清（不受 sweepSkipBoss 影响）
        if (isVanillaBoss(id.toString())) {
            return true;
        }
        // 其它 boss（mod 的）：扫 skipBoss 开关，靠反射识别
        return cfg.sweepSkipBoss && isBoss(entity);
    }

    /** 这个实体 ID 是不是原版 boss（末影龙 / 凋灵 / 监守者）。 */
    public static boolean isVanillaBoss(String entityId) {
        return entityId != null && VANILLA_BOSS_IDS.contains(entityId.toLowerCase(Locale.ROOT));
    }

    /** 配置里的排除命名空间（小写、去空）。 */
    private static Set<String> excludedNamespaces(ModConfig cfg) {
        Set<String> set = new HashSet<>();
        if (cfg.sweepExcludeNamespaces == null) {
            return set;
        }
        for (String ns : cfg.sweepExcludeNamespaces) {
            if (ns == null || ns.isBlank()) {
                continue;
            }
            set.add(ns.trim().toLowerCase(Locale.ROOT));
        }
        return set;
    }

    /** 配置里的保护名单（小写、去空）。 */
    private static Set<String> keepEntityIds(ModConfig cfg) {
        Set<String> set = new HashSet<>();
        if (cfg.sweepKeepEntities == null) {
            return set;
        }
        for (String id : cfg.sweepKeepEntities) {
            if (id == null || id.isBlank()) {
                continue;
            }
            set.add(id.trim().toLowerCase(Locale.ROOT));
        }
        return set;
    }

    // ==================== Boss 识别 ====================

    /**
     * 这个生物算不算 boss。
     * <p>
     * 判定顺序（任何一条命中就算）：
     * <ol>
     *   <li>实体自己实现了 {@code net.minecraft.world.BossEvent}（部分 mod 直接实现）</li>
     *   <li>类层级里有名字含 {@code boss} 的 {@code ServerBossEvent/BossEvent} 字段
     *       —— 原版凋灵就是这种（{@code private final ServerBossEvent bossEvent}）</li>
     *   <li>类里有名字含 {@code bossbar/bossBar} 的字段、或 {@code getBossEvent()} 之类的方法</li>
     *   <li>bool 方法 {@code isBossEvent()/isBoss()} 返回 true</li>
     * </ol>
     * 结果按<b>类</b>缓存，所以每 tick 不会反复反射。
     * <p>
     * ⚠️ 灾变（Cataclysm）这类自己画血条的 boss 抓不到 —— 用 {@code sweepKeepEntities} 名单兜。
     */
    public static boolean isBoss(Entity entity) {
        if (entity == null) {
            return false;
        }
        Class<?> type = entity.getClass();
        Boolean cached = BOSS_CACHE.get(type);
        if (cached != null) {
            return cached;
        }
        boolean boss;
        try {
            boss = detectBoss(entity, type);
        } catch (Throwable t) {
            // 反射被 mod 的类加载器/访问控制挡住时，不要影响清理主流程
            boss = false;
        }
        BOSS_CACHE.put(type, boss);
        return boss;
    }

    private static boolean detectBoss(Entity entity, Class<?> type) {
        // 注意：BossEvent 是 class 不是 interface，Entity 永远不可能是 BossEvent，
        // 所以只能"看它有没有一个装 BossEvent 的字段/方法"，不能用 instanceof。
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            // ① 名字含 boss / bar 的血条字段（原版凋灵、大多数 mod boss 都这么存）
            for (Field f : c.getDeclaredFields()) {
                String n = f.getName().toLowerCase(Locale.ROOT);
                Class<?> ft = f.getType();
                boolean isBossEventType = net.minecraft.world.BossEvent.class.isAssignableFrom(ft);
                if (isBossEventType && (n.contains("boss") || n.contains("bar"))) {
                    return true;
                }
            }
            // ② 名字含 bossbar 的字段
            for (Field f : c.getDeclaredFields()) {
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (n.contains("bossbar") || n.contains("boss_bar")) {
                    return true;
                }
            }
            for (Method m : c.getDeclaredMethods()) {
                String n = m.getName();
                if (m.getParameterCount() != 0) {
                    continue;
                }
                boolean returnsBossEvent = net.minecraft.world.BossEvent.class.isAssignableFrom(m.getReturnType());
                if (returnsBossEvent && n.toLowerCase(Locale.ROOT).contains("boss")) {
                    return true;
                }
                // ④ isBoss()/isBossEvent() 之类返回 true
                boolean boolReturn = m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class;
                String lower = n.toLowerCase(Locale.ROOT);
                if (boolReturn && (lower.equals("isboss") || lower.equals("isbossevent")
                        || lower.equals("hasbossevent"))) {
                    try {
                        m.setAccessible(true);
                        Object v = m.invoke(entity);
                        if (v instanceof Boolean b && b) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                        // 反射失败就跳过这一条
                    }
                }
            }
        }
        return false;
    }

    // ==================== 体检/诊断 ====================

    /**
     * 列出当前加载的敌对生物（给 {@code /扫地 列表} 用）。
     * <p>
     * 只列 {@code Enemy}（= 会被清理的那一类），按实体 ID 聚合，标明每类有多少只、
     * 是否被保护（命名/驯服不体现在这里，因为那是实例级的）。信息量刚好够用户把
     * 该保的 mod boss 抄进 {@code sweepKeepEntities}。
     */
    public static List<String> listHostileEntities(MinecraftServer srv) {
        ModConfig cfg = config();
        Set<String> excludeNs = cfg == null ? new HashSet<>() : excludedNamespaces(cfg);
        Set<String> keepIds = cfg == null ? new HashSet<>() : keepEntityIds(cfg);
        boolean skipBoss = cfg == null || cfg.sweepSkipBoss;

        // ID → [总数, boss数, 被名单保护数]
        Map<String, int[]> stat = new TreeMap<>();
        Map<String, Boolean> bossFlag = new LinkedHashMap<>();
        for (ServerLevel level : srv.getAllLevels()) {
            for (Entity entity : level.getAllEntities()) {
                if (!(entity instanceof Enemy) || entity instanceof Player || entity.isRemoved()) {
                    continue;
                }
                ResourceLocation id = ForgeRegistries.ENTITIES.getKey(entity.getType());
                if (id == null) {
                    continue;
                }
                String key = id.toString();
                int[] v = stat.computeIfAbsent(key, k -> new int[3]);
                v[0]++;
                boolean boss = isVanillaBoss(key) || isBoss(entity);
                if (boss) {
                    v[1]++;
                }
                boolean inList = keepIds.contains(key.toLowerCase(Locale.ROOT))
                        || keepIds.contains(id.getNamespace().toLowerCase(Locale.ROOT));
                if (inList) {
                    v[2]++;
                }
                bossFlag.put(key, boss);
            }
        }

        List<String> out = new ArrayList<>();
        if (stat.isEmpty()) {
            out.add("§7当前没有已加载的敌对生物。");
            return out;
        }
        // 按"会不会被清"排序：会被清的排前面，最需要关注
        List<Map.Entry<String, int[]>> entries = new ArrayList<>(stat.entrySet());
        entries.sort(Comparator
                .comparing((Map.Entry<String, int[]> e) -> willBeSwept(e.getKey(), bossFlag.getOrDefault(e.getKey(), false), keepIds, excludeNs, skipBoss))
                .thenComparing(Map.Entry::getKey));

        int willSweep = 0;
        for (Map.Entry<String, int[]> e : entries) {
            String id = e.getKey();
            int[] v = e.getValue();
            boolean boss = bossFlag.getOrDefault(id, false);
            boolean swept = willBeSwept(id, boss, keepIds, excludeNs, skipBoss);
            if (swept) {
                willSweep += v[0];
            }
            String tag;
            if (isVanillaBoss(id)) {
                tag = "§a原版Boss·永不清";
            } else if (v[2] > 0) {
                tag = "§a保护名单";
            } else if (boss) {
                tag = skipBoss ? "§bBoss·自动跳过" : "§cBoss·但会被清！";
            } else if (!swept) {
                tag = "§a命名空间排除";
            } else {
                tag = "§c会被清理";
            }
            out.add("§f" + id + " §7×" + v[0] + "  " + tag);
        }
        out.add(" ");
        out.add("§e共 " + entries.size() + " 种敌对生物，其中 §c" + willSweep
                + " §e只会被清。要保某个，把它的 ID 写进 §fsweepKeepEntities");
        return out;
    }

    private static boolean willBeSwept(String id, boolean boss, Set<String> keepIds,
                                       Set<String> excludeNs, boolean skipBoss) {
        String full = id.toLowerCase(Locale.ROOT);
        String ns = full.contains(":") ? full.substring(0, full.indexOf(':')) : full;
        if (excludeNs.contains(ns)) {
            return false;
        }
        if (keepIds.contains(full) || keepIds.contains(ns)) {
            return false;
        }
        // 原版 boss 硬保护（不受 sweepSkipBoss 影响）
        if (isVanillaBoss(full)) {
            return false;
        }
        return !(skipBoss && boss);
    }

    // ==================== 杂项 ====================

    /**
     * 关掉还开着的回收站界面。
     * <p>
     * 回收站马上就要被清空，界面里的东西会变成"幽灵物品"，先关掉再清最省事。
     */
    private static void closeOpenBags(MinecraftServer srv) {
        for (ServerPlayer player : srv.getPlayerList().getPlayers()) {
            if (player.containerMenu instanceof SherryBagMenu) {
                player.closeContainer();
            }
        }
    }
}
