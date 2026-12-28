package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.QQBridgeMod;
import com.qqbridge.config.ModConfig;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;

/**
 * 垃圾桶 —— 虚拟容器（纯内存，不落盘）。
 * <p>
 * 垃圾桶每清一轮，就把这一轮扫掉的掉落物塞进来；玩家用 {@code /垃圾桶 [页码]}
 * 打开原版箱子界面翻页取回（翻页靠界面右下角的箭头，见 {@link SherryBagMenu}）。
 * <p>
 * <b>存什么</b>：{@link #ITEMS} 就是全部真实数据 —— 一份份最多"一组"（物品自己的堆叠上限，
 * 且不超过 64）的 stack；同一个<b>物品种类</b>（同物品 + 同 NBT）的 stack 在列表里<b>连续</b>成一块，
 * 块的先后顺序 = 该种类在桶里首次出现的顺序。
 * <p>
 * <b>怎么显示</b>：界面按"<b>物品种类</b>"排布，<b>每个种类固定只占 1 格</b>；格子里显示"一组"
 * （该物品自己的堆叠上限，最多 64），这一种类总共有多少个写在页码栏里（{@code 共 N 种 · M 个}）。
 * <p>
 * 所以 2000 个石头只占 1 格，而不是 32 格；<b>点一次只拿一组</b>，再点再拿。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>"一组的量"统一用 {@link ItemStack#getMaxStackSize()} 判断（可堆叠物品一般是 64，
 *       剑/盔甲/工具这种不可堆叠的就是 1），<b>不写死 64</b>。</li>
 *   <li>显示格 ≠ 数据格：显示格的下标由"种类块"现算（{@link #resolve(int)}），
 *       所以取走东西、排布变短都是自动的，不存在"下标错位"。</li>
 *   <li>每页 {@value #SLOTS_PER_PAGE} 格（界面最后一行是控制栏，不放物品）；页数按<b>种类数</b>算。</li>
 *   <li>容量上限 = {@code sweepBagPages × 45} 份<b>数据 stack</b>，装不下就丢弃并记一条日志。</li>
 *   <li>只在服务器主线程里被读写（清理与开界面都在主线程），方法上加 synchronized 只作兜底。</li>
 * </ul>
 */
public final class SherryBag {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 每页 45 格（箱子界面 6 行 × 9 列里的第 1~5 行；最后一行留给翻页控制栏） */
    public static final int SLOTS_PER_PAGE = 45;

    /** 配置读不到时的兜底页数 */
    private static final int DEFAULT_PAGES = 10;
    /** 页数硬上限 */
    private static final int MAX_PAGES = 200;

    /** 桶内容：真实数据。同种类的 stack 连续成块，块序 = 种类首次出现序 */
    private static final List<ItemStack> ITEMS = new ArrayList<>();

    private SherryBag() {
    }

    /** 当前配置（可能为 null：服务器还没启动完）。 */
    private static ModConfig config() {
        QQBridgeMod mod = QQBridgeMod.instance();
        return mod == null ? null : mod.config();
    }

    /** 自动扩容出来的页数（满了就 +1，最多 MAX_PAGES 页） */
    private static int autoPages = 0;

    /** 垃圾桶容量（数据 stack 上限）= sweepBagPages × 45，满了会自动再加页。 */
    public static int capacity() {
        int pages = DEFAULT_PAGES;
        ModConfig cfg = config();
        if (cfg != null && cfg.sweepBagPages > 0) {
            pages = Math.min(cfg.sweepBagPages, MAX_PAGES);
        }
        if (autoPages > pages) {
            pages = Math.min(autoPages, MAX_PAGES);
        }
        return pages * SLOTS_PER_PAGE;
    }

    /** 满了就自动扩容一页；已经到硬上限则返回原值。 */
    private static int growCapacity(int cap) {
        int pages = Math.max(1, cap / SLOTS_PER_PAGE);
        if (pages < MAX_PAGES) {
            autoPages = pages + 1;
            return autoPages * SLOTS_PER_PAGE;
        }
        return cap;
    }

    // ==================== 存储 ====================

    /**
     * 把一份物品放进垃圾桶。
     * <p>
     * 先并进<b>已有的同种类块</b>（同物品 + 同 NBT），没有这个种类才在末尾开新块 ——
     * 块的顺序因此天然就是"该种类首次出现的顺序"。超出容量上限的部分丢弃并记日志。
     * 不会修改传进来的 stack（调用方给的那份由调用方自己处理）。
     */
    public static synchronized void addStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        int cap = capacity();
        int remaining = stack.getCount();
        int max = maxStackSize(stack);

        // 1) 找同种类的块
        int start = findKindBlock(stack);
        if (start >= 0) {
            // 先压实一次：顺手收拾掉原版可能留下的空格子，也保证"除最后一格外都装满"
            compactBlock(start, blockEnd(start));
            int end = blockEnd(start);
            if (end > start) {
                ItemStack last = ITEMS.get(end - 1);
                int move = Math.min(Math.max(0, max - last.getCount()), remaining);
                if (move > 0) {
                    last.grow(move);
                    remaining -= move;
                }
                // 剩下的在块尾接着开满格（保持"同种类连续"）
                while (remaining > 0) {
                    if (ITEMS.size() >= cap) {
                        int expanded = growCapacity(cap);
                        if (expanded <= cap) {
                            logDropped(cap, remaining, stack);
                            return;
                        }
                        cap = expanded;
                    }
                    int put = Math.min(remaining, max);
                    ITEMS.add(end, withCount(stack, put));
                    end++;
                    remaining -= put;
                }
                return;
            }
        }

        // 2) 新种类（或者上面那块被压实成空了）：在末尾开块
        while (remaining > 0) {
            if (ITEMS.size() >= cap) {
                int expanded = growCapacity(cap);
                if (expanded <= cap) {
                    logDropped(cap, remaining, stack);
                    return;
                }
                cap = expanded;
            }
            int put = Math.min(remaining, max);
            ITEMS.add(withCount(stack, put));
            remaining -= put;
        }
    }

    /**
     * 一组的量：物品自己的堆叠上限，且不超过 64。
     * <p>
     * 不可堆叠的物品（{@code getMaxStackSize() == 1}，比如剑、盔甲、工具）在这里就是 1，
     * 所以"点省略格给一整组"对它们自然就是给 1 个，不需要另写一套判断。
     */
    /** 1.19.2 没有 copyWithCount：copy 完再 setCount。 */
    private static ItemStack withCount(ItemStack stack, int n) {
        ItemStack c = stack.copy();
        c.setCount(Math.max(0, n));
        return c;
    }

    private static int maxStackSize(ItemStack stack) {
        int max = stack.getMaxStackSize();
        if (max < 1) {
            max = 1;
        }
        return Math.min(max, 64);
    }

    /** 物品注册名（写日志用，不带中文/颜色）。 */
    private static String itemId(ItemStack stack) {
        try {
            return ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** 容量满了：丢掉剩下的，和以前的规矩一样。 */
    private static void logDropped(int cap, int remaining, ItemStack stack) {
        LOGGER.info("[QQBridge] 垃圾桶已满（{} 格），丢弃 {} 个 {}", cap, remaining, itemId(stack));
    }

    /** 清空整个垃圾桶（每轮清理前调用：上一轮的东西作废）。 */
    public static synchronized void clear() {
        ITEMS.clear();
        autoPages = 0;
    }

    /** 已占用的<b>数据格</b>数（不含空格子；界面上按种类合并后看到的是 {@link #displaySlots()}）。 */
    public static synchronized int size() {
        int n = 0;
        for (ItemStack stack : ITEMS) {
            if (stack != null && !stack.isEmpty()) {
                n++;
            }
        }
        return n;
    }

    /** 物品总个数（所有 stack 的 count 之和）。 */
    public static synchronized int totalCount() {
        int n = 0;
        for (ItemStack stack : ITEMS) {
            if (stack != null) {
                n += stack.getCount();
            }
        }
        return n;
    }

    /** 桶是不是空的。 */
    public static synchronized boolean isEmpty() {
        return size() == 0;
    }

    // ==================== 种类块的定位 ====================

    /** 两份 stack 算不算"同一类"（同物品 + 同 NBT）。 */
    private static boolean sameKind(ItemStack a, ItemStack b) {
        return a != null && b != null && !a.isEmpty() && !b.isEmpty() && ItemStack.isSameItemSameTags(a, b);
    }

    /**
     * 从 start 起的"同种类块"结束下标（不含）。
     * <p>
     * 块首那一格可能被原版临时掏空（count = 0，物品还在），所以先找块内第一份非空 stack 当样本；
     * 万一整块都空了（极短的一瞬间），就把它并进后面那一块，等压实的时候一起收拾掉。
     */
    private static int blockEnd(int start) {
        ItemStack proto = null;
        int i = start;
        for (; i < ITEMS.size(); i++) {
            ItemStack s = ITEMS.get(i);
            if (s == null || s.isEmpty()) {
                if (proto == null) {
                    continue; // 块首被掏空：仍算在本块里，继续往后找样本
                }
                break;        // 块中间出现空格子：块到此为止
            }
            if (proto == null) {
                proto = s;
            } else if (!sameKind(proto, s)) {
                break;
            }
        }
        return i;
    }

    /** 块内所有 stack 的数量总和。 */
    private static int blockTotal(int start, int end) {
        int n = 0;
        for (int i = start; i < end; i++) {
            ItemStack s = ITEMS.get(i);
            if (s != null) {
                n += s.getCount();
            }
        }
        return n;
    }

    /** 块内第一份非空 stack（当"这种物品长什么样"的样本）；整块空了返回 null。 */
    private static ItemStack firstNonEmpty(int start, int end) {
        for (int i = start; i < end; i++) {
            ItemStack s = ITEMS.get(i);
            if (s != null && !s.isEmpty()) {
                return s;
            }
        }
        return null;
    }

    /** 找 stack 所属（或应当并入）的种类块起点；没有返回 -1。 */
    private static int findKindBlock(ItemStack stack) {
        int i = 0;
        while (i < ITEMS.size()) {
            int end = blockEnd(i);
            ItemStack proto = firstNonEmpty(i, end);
            if (proto != null && ItemStack.isSameItemSameTags(proto, stack)) {
                return i;
            }
            i = Math.max(end, i + 1);
        }
        return -1;
    }

    /**
     * 把 [start, end) 这一块的物品总量改成 total：重新摊成一份份 stack，装满为止。
     * <p>
     * ⚠️ <b>总是换新对象，绝不就地改旧的</b> —— 按数字键把某一格换进快捷栏时，原版会把那份
     * stack 对象直接塞进玩家背包，这里要是就地 shrink，等于把玩家刚拿到的东西改没了。
     */
    private static void rebuildBlock(int start, int end, ItemStack proto, int total) {
        if (start < 0 || start >= end || end > ITEMS.size()) {
            return;
        }
        int max = maxStackSize(proto);
        int need = total <= 0 ? 0 : (total + max - 1) / max;
        int rest = total;
        for (int i = 0; i < need; i++) {
            int put = Math.min(max, rest);
            rest -= put;
            int at = start + i;
            if (at < end) {
                ITEMS.set(at, withCount(proto, put));
            } else {
                // 兜底：总量只会变少，正常走不到这里
                ITEMS.add(at, withCount(proto, put));
                end++;
            }
        }
        for (int i = end - 1; i >= start + need; i--) {
            ITEMS.remove(i);
        }
    }

    /** 把 [start, end) 这一块压实（总量不变、除最后一格外都装满）；整块空了就删掉。 */
    private static void compactBlock(int start, int end) {
        if (start < 0 || start >= end || end > ITEMS.size()) {
            return;
        }
        ItemStack proto = firstNonEmpty(start, end);
        int total = blockTotal(start, end);
        if (proto == null || total <= 0) {
            for (int i = end - 1; i >= start; i--) {
                ITEMS.remove(i);
            }
            return;
        }
        rebuildBlock(start, end, proto, total);
    }

    /** 把列表里彻底空掉的 stack 清掉（原版偶尔会掏空某一格又不通知我们）。 */
    private static void pruneEmpty() {
        for (int i = ITEMS.size() - 1; i >= 0; i--) {
            ItemStack s = ITEMS.get(i);
            if (s == null || s.isEmpty()) {
                ITEMS.remove(i);
            }
        }
    }

    /** 回收末尾的空格子。 */
    private static void trimTail() {
        while (!ITEMS.isEmpty()) {
            ItemStack last = ITEMS.get(ITEMS.size() - 1);
            if (last != null && !last.isEmpty()) {
                return;
            }
            ITEMS.remove(ITEMS.size() - 1);
        }
    }

    // ==================== 显示排布（③：同种类合并，每类最多 2 格） ====================

    /**
     * 一个"显示格"的定位结果。
     * <p>
     * {@code physStart}/{@code physEnd} 是该种类在 {@link #ITEMS} 里的区间（左闭右开），
     * {@code total} 是该种类总量，{@code max} 是一组的量，
     * {@code omitted} = true 表示这是"省略格"（同一类的第 2 格，纯入口，不是真实 stack）。
     */
    private static final class Display {

        final int physStart;
        final int physEnd;
        final int total;
        final int max;
        final boolean omitted;

        Display(int physStart, int physEnd, int total, int max, boolean omitted) {
            this.physStart = physStart;
            this.physEnd = physEnd;
            this.total = total;
            this.max = max;
            this.omitted = omitted;
        }
    }

    /** 把"显示格下标"解析成"哪一类的哪一格"；越界返回 null。 */
    private static Display resolve(int displayIndex) {
        if (displayIndex < 0) {
            return null;
        }
        int slot = 0; // 已经排到第几个显示格
        int i = 0;
        while (i < ITEMS.size()) {
            int end = blockEnd(i);
            ItemStack proto = firstNonEmpty(i, end);
            int total = blockTotal(i, end);
            if (proto == null || total <= 0) {
                i = Math.max(end, i + 1);
                continue;
            }
            int max = maxStackSize(proto);
            if (displayIndex == slot) {
                // 一个种类<b>只占 1 格</b>：格子里是"一组"，剩余多少写在名字/页码里
                return new Display(i, end, total, max, false);
            }
            slot++;
            i = end;
        }
        return null;
    }

    /** 合并排布后要占多少格（每个种类固定 1 格）。 */
    public static synchronized int displaySlots() {
        trimTail();
        int n = 0;
        int i = 0;
        while (i < ITEMS.size()) {
            int end = blockEnd(i);
            ItemStack proto = firstNonEmpty(i, end);
            int total = blockTotal(i, end);
            if (proto == null || total <= 0) {
                i = Math.max(end, i + 1);
                continue;
            }
            n += 1;
            i = end;
        }
        return n;
    }

    /** 总页数（按合并后的排布算：每页 {@value #SLOTS_PER_PAGE} 格；空桶也算 1 页）。 */
    public static synchronized int pageCount() {
        int used = displaySlots();
        if (used <= 0) {
            return 1;
        }
        return (used + SLOTS_PER_PAGE - 1) / SLOTS_PER_PAGE;
    }

    /**
     * 把页码夹进 {@code [0, 总页数 - 1]}。
     * <p>
     * 排布是随拿随变的（一个种类被拿光就会腾出一格甚至两格），所以页码一定要夹一下，
     * 免得界面停在"已经不存在的第 5 页"上，一屏空格子。
     */
    public static synchronized int clampPage(int page) {
        int last = Math.max(0, pageCount() - 1);
        if (page < 0) {
            return 0;
        }
        return Math.min(page, last);
    }

    /**
     * 第 index 个显示格是不是"省略格"。
     * <p>
     * v1.8.2 起<b>不再有省略格</b>：每个物品种类固定只占 1 格，剩下的数量写在页码栏里。
     * 这个方法保留只为兼容旧调用点，永远返回 false。
     */
    public static synchronized boolean isOmitted(int index) {
        return false;
    }

    /**
     * 读第 index 个显示格 —— 返回 {@link #ITEMS} 里该种类的<b>第一份真实 stack</b>。
     * <p>
     * 块是压实过的（除最后一格外都装满），所以它天然就是"一组"（最多 {@code getMaxStackSize()} 个）。
     * 原版会就地改这个 stack（shift 合并、{@code setByPlayer}），扣数据走 {@link #setDisplay(int, ItemStack)}。
     *
     * @return 越界返回 {@link ItemStack#EMPTY}
     */
    public static synchronized ItemStack getDisplay(int index) {
        Display d = resolve(index);
        if (d == null) {
            return ItemStack.EMPTY;
        }
        ItemStack first = ITEMS.get(d.physStart);
        return first == null ? ItemStack.EMPTY : first;
    }

    /** 这一格代表的种类<b>总共有多少个</b>（一组 + 没显示出来的那些）；越界/空返回 0。 */
    public static synchronized int totalOf(int index) {
        Display d = resolve(index);
        return d == null ? 0 : d.total;
    }

    /**
     * 兼容旧接口：不再有"省略格"，永远返回 0。
     */
    public static synchronized int omittedCount(int index) {
        return 0;
    }

    /**
     * 从第 index 个显示格取走最多 amount 个（普通格 / 省略格都走这里）。
     * <p>
     * 只动真实数据：从该种类总量里扣，再把这一块重新压实（除最后一格外都装满）。
     *
     * @return 取出的干净拷贝（不含"省略"那种显示用的名字）；空格 / 越界返回 EMPTY
     */
    public static synchronized ItemStack takeDisplay(int index, int amount) {
        Display d = resolve(index);
        if (d == null) {
            return ItemStack.EMPTY;
        }
        ItemStack proto = firstNonEmpty(d.physStart, d.physEnd);
        if (proto == null) {
            return ItemStack.EMPTY;
        }
        int n = Math.min(Math.max(amount, 0), d.total);
        if (n <= 0) {
            return ItemStack.EMPTY;
        }
        ItemStack out = withCount(proto, n);
        rebuildBlock(d.physStart, d.physEnd, proto, d.total - n);
        return out;
    }

    /**
     * 从第 index 个显示格代表的种类取<b>一整组</b>：
     * 可堆叠物品就是 {@code getMaxStackSize()} 个（例如 64），不可堆叠物品就是 1 个；
     * 剩下的不足一组就给剩下的；拿光了这一类整块消失，后面的种类自动往上补。
     */
    public static synchronized ItemStack takeGroup(int index) {
        Display d = resolve(index);
        if (d == null) {
            return ItemStack.EMPTY;
        }
        return takeDisplay(index, d.max);
    }

    /** 不解包，先看看"一整组"长什么样（创造模式中键克隆用）。 */
    public static synchronized ItemStack peekGroup(int index) {
        Display d = resolve(index);
        if (d == null) {
            return ItemStack.EMPTY;
        }
        ItemStack proto = firstNonEmpty(d.physStart, d.physEnd);
        if (proto == null) {
            return ItemStack.EMPTY;
        }
        return withCount(proto, Math.min(d.max, d.total));
    }

    /**
     * 回写第 index 个显示格（原版 {@code Slot#setByPlayer(EMPTY)} 会走到这里，比如按数字键
     * 把这一格换进快捷栏）。
     * <p>
     * 桶里只出不进：非空回写一律忽略（{@code canPlaceItem}/{@code mayPlace} 也都是 false）；
     * 空回写 = "这一格现在显示的那些已经交给玩家了"，把它们从真实数据里扣掉，并把块压实。
     */
    /**
     * 旧版"把格子清空就算取走"的入口 —— <b>现在什么都不做</b>。
     * <p>
     * v1.8.2 起所有取走动作都由 {@link SherryBagMenu} 自己调 {@link #takeGroup(int)} /
     * {@link #takeDisplay(int, int)} 完成（一次一组，避免原版整堆挪时多拿）。
     * 如果还让这里按"格子空了"扣一次，就会和那边扣两次。
     */
    public static synchronized void setDisplay(int index, ItemStack stack) {
        if (stack != null && !stack.isEmpty()) {
            LOGGER.debug("[QQBridge] 忽略往垃圾桶里塞东西的请求: {}", itemId(stack));
        }
        // 不扣数据：取走已经由菜单那边显式调用 takeGroup/takeDisplay 处理
    }
}
