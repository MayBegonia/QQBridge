package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.QQBridgeMod;
import com.qqbridge.config.ModConfig;
import com.qqbridge.onebot.OneBotClient;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 异常移动检测：抓"RTP 到未加载区域"这种真正会卡服的传送。
 * <p>
 * 设计取舍：/tpa、/home 也会远距离传送，但目的地是<b>已探索区块</b>，不触发区块生成。
 * 所以不能只看距离，而是：
 * <ol>
 *   <li><b>距离阈值拉高</b>（{@code movementTeleportBlocks}，默认 10000 格）；</li>
 *   <li><b>传送后 1 秒内是否有卡顿</b>（{@code movementLagMs}，默认 500ms）——
 *       新区块生成几乎必然伴随一次长 tick，这是"RTP 到未加载区"最强的信号；</li>
 *   <li><b>高频远距离传送</b>（{@code movementTeleportWindowSeconds} 内超过
 *       {@code movementTeleportMaxPerWindow} 次）。</li>
 * </ol>
 * 命中后公屏播报 + 记历史，可用 {@code /移动记录} 查询。
 */
@Mod.EventBusSubscriber(modid = QQBridgeMod.MOD_ID)
public final class MovementWatch {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss");

    private static final Map<UUID, State> STATES = new HashMap<>();
    private static final Deque<Record> HISTORY = new ArrayDeque<>();
    private static final int HISTORY_MAX = 200;

    /** 服务器 tick 计数与上一 tick 时长（用来判断"传送后卡不卡"） */
    private static long TICKS = 0L;
    private static long lastTickAt = 0L;
    private static long lastTickMs = 0L;

    public static final class Record {
        public final long at;
        public final String player;
        public final String type;
        public final double value;
        public final String dim;
        public final double fromX, fromY, fromZ;
        public final double toX, toY, toZ;
        public final long lagMs;

        Record(long at, String player, String type, double value, String dim,
               double fx, double fy, double fz, double tx, double ty, double tz, long lagMs) {
            this.at = at;
            this.player = player;
            this.type = type;
            this.value = value;
            this.dim = dim;
            this.fromX = fx;
            this.fromY = fy;
            this.fromZ = fz;
            this.toX = tx;
            this.toY = ty;
            this.toZ = tz;
            this.lagMs = lagMs;
        }
    }

    /** 待定：传送后观察 20 tick 内的最大卡顿，再决定要不要播报 */
    private static final class Pending {
        final double dist;
        final String dim;
        final double fx, fy, fz, tx, ty, tz;
        final long deadlineTick;
        long maxLag;

        Pending(double dist, String dim, double fx, double fy, double fz,
                double tx, double ty, double tz, long deadlineTick) {
            this.dist = dist;
            this.dim = dim;
            this.fx = fx;
            this.fy = fy;
            this.fz = fz;
            this.tx = tx;
            this.ty = ty;
            this.tz = tz;
            this.deadlineTick = deadlineTick;
        }
    }

    private static final class State {
        double lastX, lastY, lastZ;
        String lastDim = "";
        boolean primed;
        double accDist;
        int accTicks;
        int fastSeconds;
        long lastAlertAt;
        Pending pending;
        final Deque<Long> tpTimes = new ArrayDeque<>();
    }

    private MovementWatch() {
    }

    /** 统计每 tick 耗时（START 阶段记录间隔）。 */
    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        long now = System.currentTimeMillis();
        if (lastTickAt > 0L) {
            lastTickMs = now - lastTickAt;
        }
        lastTickAt = now;
        TICKS++;
    }

    @SubscribeEvent
    public static void onPlayerTick(TickEvent.PlayerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (!(event.player instanceof ServerPlayer sp)) {
            return;
        }
        QQBridgeMod mod = QQBridgeMod.instance();
        if (mod == null) {
            return;
        }
        ModConfig cfg = mod.config();
        if (cfg == null || !cfg.movementWatchEnabled) {
            return;
        }

        UUID id = sp.getUUID();
        State st = STATES.computeIfAbsent(id, k -> new State());
        double x = sp.getX();
        double y = sp.getY();
        double z = sp.getZ();
        String dim = sp.getLevel().dimension().location().toString();

        // 有待定传送：收集这 20 tick 内的最大卡顿
        if (st.pending != null) {
            if (lastTickMs > st.pending.maxLag) {
                st.pending.maxLag = lastTickMs;
            }
            if (TICKS >= st.pending.deadlineTick) {
                Pending p = st.pending;
                st.pending = null;
                finishTeleport(mod, cfg, sp, st, p);
            }
        }

        if (!st.primed || !dim.equals(st.lastDim)) {
            st.lastX = x;
            st.lastY = y;
            st.lastZ = z;
            st.lastDim = dim;
            st.primed = true;
            st.accDist = 0;
            st.accTicks = 0;
            st.fastSeconds = 0;
            return;
        }

        double dx = x - st.lastX;
        double dy = y - st.lastY;
        double dz = z - st.lastZ;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double fromX = st.lastX, fromY = st.lastY, fromZ = st.lastZ;

        st.lastX = x;
        st.lastY = y;
        st.lastZ = z;

        // ---- 远距离传送 ----
        if (dist > cfg.movementTeleportBlocks) {
            st.accDist = 0;
            st.accTicks = 0;
            st.fastSeconds = 0;
            if (st.pending == null) {
                st.pending = new Pending(dist, dim, fromX, fromY, fromZ, x, y, z, TICKS + 20);
                st.pending.maxLag = lastTickMs;
            }
            return;
        }

        // ---- 超速 ----
        st.accDist += dist;
        st.accTicks++;
        if (st.accTicks >= 20) {
            double bps = st.accDist;
            if (bps > cfg.movementMaxBlocksPerSecond) {
                st.fastSeconds++;
                if (st.fastSeconds >= cfg.movementSpeedSeconds) {
                    long now = System.currentTimeMillis();
                    if (now - st.lastAlertAt >= cfg.movementAlertCooldownSeconds * 1000L) {
                        st.lastAlertAt = now;
                        emit(mod, cfg, sp, "超速", bps, dim, fromX, fromY, fromZ, x, y, z, 0L);
                    }
                    st.fastSeconds = 0;
                }
            } else {
                st.fastSeconds = 0;
            }
            st.accDist = 0;
            st.accTicks = 0;
        }
    }

    /** 传送观察窗口结束：判断是"普通远传"还是"到未加载区（伴随卡顿）"，以及是否高频。 */
    private static void finishTeleport(QQBridgeMod mod, ModConfig cfg, ServerPlayer sp, State st, Pending p) {
        long now = System.currentTimeMillis();
        st.tpTimes.addLast(now);
        long windowMs = Math.max(60, cfg.movementTeleportWindowSeconds) * 1000L;
        while (!st.tpTimes.isEmpty() && now - st.tpTimes.peekFirst() > windowMs) {
            st.tpTimes.removeFirst();
        }
        boolean frequent = st.tpTimes.size() > Math.max(1, cfg.movementTeleportMaxPerWindow);
        boolean lagged = p.maxLag >= cfg.movementLagMs;

        if (now - st.lastAlertAt < cfg.movementAlertCooldownSeconds * 1000L) {
            return;
        }
        if (!lagged && !frequent) {
            return;
        }

        st.lastAlertAt = now;
        String type = lagged ? "传送卡顿" : "高频传送";
        emit(mod, cfg, sp, type, p.dist, p.dim, p.fx, p.fy, p.fz, p.tx, p.ty, p.tz, p.maxLag);
    }

    private static void emit(QQBridgeMod mod, ModConfig cfg, ServerPlayer sp, String type,
                             double value, String dim,
                             double fx, double fy, double fz, double tx, double ty, double tz, long lagMs) {
        Record r = new Record(System.currentTimeMillis(), sp.getGameProfile().getName(), type,
                value, dim, fx, fy, fz, tx, ty, tz, lagMs);
        synchronized (HISTORY) {
            HISTORY.addFirst(r);
            while (HISTORY.size() > HISTORY_MAX) {
                HISTORY.removeLast();
            }
        }

        StringBuilder chat = new StringBuilder("§e[检测] §f").append(r.player);
        if (type.equals("传送卡顿")) {
            chat.append(" §e传送了 §c").append(fmt(value)).append(" §e格，服务器卡顿 §c")
                    .append(lagMs).append("ms");
        } else if (type.equals("超速")) {
            chat.append(" §e跑得太快：§c").append(fmt(value)).append(" §e格/秒");
        } else {
            chat.append(" §e").append(type).append("：§c").append(fmt(value)).append(" §e格");
            if (lagMs > 0) {
                chat.append("§7（卡顿 ").append(lagMs).append("ms）");
            }
        }
        String text = chat.toString();
        LOGGER.warn("[QQBridge] {}", stripColors(text));

        try {
            if (cfg.movementBroadcast) {
                com.qqbridge.service.Compat.broadcast(sp.getServer(), new net.minecraft.network.chat.TextComponent(text));
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 公屏播报失败: {}", e.toString());
        }

        if (cfg.movementWarnPlayer) {
            try {
                sp.displayClientMessage(new net.minecraft.network.chat.TextComponent("§c[检测] 移动异常，已被记录"), true);
            } catch (Exception ignored) {
            }
        }

        if (!cfg.movementAlertQq) {
            return;
        }
        OneBotClient client = mod.client();
        if (client == null) {
            return;
        }
        List<Long> targets = new ArrayList<>();
        if (cfg.movementAlertQqs != null && !cfg.movementAlertQqs.isEmpty()) {
            targets.addAll(cfg.movementAlertQqs);
        } else if (cfg.adminQQs != null) {
            targets.addAll(cfg.adminQQs);
        }
        String qq = "【异常移动】" + r.player + "\n"
                + "类型: " + type + "\n"
                + "距离: " + fmt(value) + " 格\n"
                + (lagMs > 0 ? ("卡顿: " + lagMs + " ms\n") : "")
                + "维度: " + dim;
        for (Long q : targets) {
            try {
                client.sendPrivateMessage(q, qq);
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 发送移动告警失败: {}", e.toString());
            }
        }
    }

    /** 供其它检测（如新区块生成）往历史里写一条记录。 */
    public static void addExternalRecord(ServerPlayer sp, String type, double value, String dim) {
        double x = sp.getX(), y = sp.getY(), z = sp.getZ();
        Record r = new Record(System.currentTimeMillis(), sp.getGameProfile().getName(), type,
                value, dim, x, y, z, x, y, z, 0L);
        synchronized (HISTORY) {
            HISTORY.addFirst(r);
            while (HISTORY.size() > HISTORY_MAX) {
                HISTORY.removeLast();
            }
        }
    }

    public static List<Record> recent(int n) {
        List<Record> out = new ArrayList<>();
        synchronized (HISTORY) {
            int i = 0;
            for (Record r : HISTORY) {
                if (i++ >= n) {
                    break;
                }
                out.add(r);
            }
        }
        return out;
    }

    /** 紧凑版（游戏内 /移动记录 用，一行一条） */
    public static String formatRecent(int n) {
        List<Record> list = recent(n);
        if (list.isEmpty()) {
            return "最近没有异常移动记录。";
        }
        StringBuilder sb = new StringBuilder("【异常移动记录】最近 " + list.size() + " 条\n");
        int idx = 1;
        for (Record r : list) {
            sb.append(idx++).append(". ").append(r.player).append(" ").append(valueText(r))
                    .append(" ").append(time(r.at)).append(" ").append(r.dim).append('\n');
        }
        return sb.toString().trim();
    }

    /** 一条记录的核心数值（按类型显示不同单位）。 */
    private static String valueText(Record r) {
        if (r.type.contains("新区块")) {
            return "生成 " + (int) r.value + " 个新区块/10秒";
        }
        if (r.type.contains("超速")) {
            return "速度 " + fmt(r.value) + " 格/秒";
        }
        return "传送 " + fmt(r.value) + " 格" + (r.lagMs > 0 ? "（卡顿 " + r.lagMs + "ms）" : "");
    }

    /** 详细版（QQ 查询用，带坐标与完整信息） */
    public static String formatRecentDetailed(int n) {
        List<Record> list = recent(n);
        if (list.isEmpty()) {
            return "最近没有异常移动记录。";
        }
        StringBuilder sb = new StringBuilder("【异常移动记录】最近 " + list.size() + " 条\n");
        sb.append("（时间 / 玩家 / 类型 / 距离 / 卡顿 / 维度 / 传送前后坐标）\n");
        int idx = 1;
        for (Record r : list) {
            sb.append(idx++).append(") ").append(r.player).append('\n');
            sb.append("   时间: ").append(time(r.at)).append('\n');
            sb.append("   类型: ").append(r.type).append('\n');

            if (r.type.contains("新区块")) {
                sb.append("   生成: ").append((int) r.value).append(" 个新区块 / 10 秒\n");
                sb.append("   维度: ").append(r.dim).append('\n');
                sb.append("   位置: ").append(fmt(r.toX)).append(", ").append(fmt(r.toY))
                        .append(", ").append(fmt(r.toZ)).append('\n');
            } else if (r.type.contains("超速")) {
                sb.append("   速度: ").append(fmt(r.value)).append(" 格/秒\n");
                sb.append("   维度: ").append(r.dim).append('\n');
                sb.append("   位置: ").append(fmt(r.toX)).append(", ").append(fmt(r.toY))
                        .append(", ").append(fmt(r.toZ)).append('\n');
            } else {
                sb.append("   距离: ").append(fmt(r.value)).append(" 格\n");
                if (r.lagMs > 0) {
                    sb.append("   卡顿: ").append(r.lagMs).append(" ms\n");
                }
                sb.append("   维度: ").append(r.dim).append('\n');
                sb.append("   从: ").append(fmt(r.fromX)).append(", ").append(fmt(r.fromY))
                        .append(", ").append(fmt(r.fromZ)).append('\n');
                sb.append("   到: ").append(fmt(r.toX)).append(", ").append(fmt(r.toY))
                        .append(", ").append(fmt(r.toZ)).append('\n');
            }
        }
        return sb.toString().trim();
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        try {
            STATES.remove(event.getEntity().getUUID());
            ChunkWatch.forget(event.getEntity().getUUID());
        } catch (Exception ignored) {
        }
    }

    private static String time(long ms) {
        return TIME.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()));
    }

    private static String fmt(double v) {
        return String.format("%.1f", v);
    }

    /** 去掉 § 颜色码（写日志用，避免出现孤立字母） */
    public static String stripColors(String s) {
        return s == null ? "" : s.replaceAll("§[0-9a-fk-orA-FK-OR]", "");
    }
}
