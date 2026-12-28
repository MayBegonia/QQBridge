package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 已领取记录 —— 谁从垃圾桶里拿走了什么（纯内存，不落盘）。
 * <p>
 * 玩家在 {@link SherryBagMenu} 里把东西取走时记一条，之后可以点界面第 47 格的
 * 「已领取记录」按钮回看（见 {@link SherryBagContainer} 的 CLAIMS 视图）。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>一条记录 = 玩家名 + 物品（含完整 NBT/组件的<b>拷贝</b>）+ 时间戳。</li>
 *   <li>容量上限 {@value #MAX_ENTRIES} 条，超了丢最旧的，所以内存占用有天花板。</li>
 *   <li>读出来是<b>最新在前</b>的（{@link #get(int)} 的 0 号是最新那条），方便"谁刚拿走了什么"。</li>
 *   <li><b>不随每轮扫地清空</b>：这是历史记录，只受容量上限和重启影响
 *       （{@link SweepService} 只管 {@link SherryBag}，不会碰这里）。</li>
 *   <li>已知限制：玩家在界面里按 <b>Q 键把物品丢到地上</b>（{@code ClickType.THROW}）不走
 *       {@code Slot#onTake}，<b>不会</b>被记进来 —— 主动丢弃不算"被人拿走"。</li>
 *   <li>只在服务器主线程里被读写，方法上加 synchronized 只作兜底。</li>
 * </ul>
 */
public final class SherryClaimLog {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 容量上限（条）；超了丢最旧的。450 = 10 页 × 45 格。 */
    public static final int MAX_ENTRIES = 450;

    /** 时间戳的显示格式（服务器本地时区，例如 {@code 07-28 21:03}） */
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** 历史记录：下标 0 最旧、末尾最新。 */
    private static final List<Entry> ENTRIES = new ArrayList<>();

    /** 上一条控制台日志的"玩家 + 物品"特征，用来压掉同一个人连取同一物品的刷屏 */
    private static String lastLogKey;

    private SherryClaimLog() {
    }

    /**
     * 记一条领取记录（stack 会被拷贝一份存下来，调用方那份随便改）。
     *
     * @param playerName 玩家名
     * @param stack      被拿走的物品（含 NBT/组件）
     */
    public static synchronized void record(String playerName, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        Entry entry = new Entry(playerName == null ? "?" : playerName, stack.copy(), System.currentTimeMillis());
        ENTRIES.add(entry);
        while (ENTRIES.size() > MAX_ENTRIES) {
            ENTRIES.remove(0);
        }
        logTake(entry);
    }

    /**
     * 控制台日志：同一个玩家连续取同一种物品时只写 debug，避免 shift 点击一口气刷满日志。
     * <p>
     * 记录本身（{@link #ENTRIES}）照记不误，这里压的只是控制台输出。
     */
    private static void logTake(Entry entry) {
        String key = entry.player + "|" + itemId(entry.stack);
        if (key.equals(lastLogKey)) {
            LOGGER.debug("[QQBridge] {} 从垃圾桶取走了 {} 个 {}", entry.player, entry.stack.getCount(), itemId(entry.stack));
        } else {
            LOGGER.info("[QQBridge] {} 从垃圾桶取走了 {} 个 {}", entry.player, entry.stack.getCount(), itemId(entry.stack));
        }
        lastLogKey = key;
    }

    /** 物品注册名（写日志用，不带中文/颜色）。 */
    private static String itemId(ItemStack stack) {
        try {
            return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** 现有记录条数。 */
    public static synchronized int size() {
        return ENTRIES.size();
    }

    /** 总页数（没有记录也算 1 页，方便提示）。 */
    public static synchronized int pageCount() {
        if (ENTRIES.isEmpty()) {
            return 1;
        }
        return (ENTRIES.size() + SherryBag.SLOTS_PER_PAGE - 1) / SherryBag.SLOTS_PER_PAGE;
    }

    /**
     * 读第 index 条，<b>最新的在前</b>（{@code get(0)} = 最新的一条）。
     * <p>
     * 内部仍旧按"越加越新"追加存放，只是这里把下标反过来取：这样容量上限丢的永远是数组
     * 头部的<b>最旧</b>那条，而界面第 1 页看到的永远是<b>最新</b>的 45 条。
     *
     * @return 越界返回 {@code null}
     */
    public static synchronized Entry get(int index) {
        if (index < 0 || index >= ENTRIES.size()) {
            return null;
        }
        return ENTRIES.get(ENTRIES.size() - 1 - index);
    }

    /** 清空记录（目前没人调用；留作运维/调试用，扫地流程不会碰它）。 */
    public static synchronized void clear() {
        ENTRIES.clear();
        lastLogKey = null;
    }

    /** 一条领取记录：谁、什么东西（含完整 NBT/组件）、什么时候。 */
    public static final class Entry {

        private final String player;
        private final ItemStack stack;
        private final long timeMillis;

        Entry(String player, ItemStack stack, long timeMillis) {
            this.player = player;
            this.stack = stack;
            this.timeMillis = timeMillis;
        }

        /** 玩家名。 */
        public String player() {
            return player;
        }

        /**
         * 被拿走的物品（含完整 NBT/组件的拷贝，数量就是当时拿走的数量）。
         * <p>
         * 返回的就是内部对象（跟 {@link SherryBag#getDisplay(int)} 一个规矩）：<b>要改请先 copy()</b>。
         */
        public ItemStack stack() {
            return stack;
        }

        /** 时间戳（毫秒）。 */
        public long timeMillis() {
            return timeMillis;
        }

        /** 时间的可读写法，例如 {@code 07-28 21:03}。 */
        public String timeText() {
            return TIME_FORMAT.format(Instant.ofEpochMilli(timeMillis));
        }
    }
}
