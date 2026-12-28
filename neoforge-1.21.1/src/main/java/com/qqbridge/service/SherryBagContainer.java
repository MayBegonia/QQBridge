package com.qqbridge.service;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;

/**
 * 回收站的其中一页，包装成"原版 6 行箱子"形状的容器（54 格），再塞进 {@link SherryBagMenu} 打开。
 * <p>
 * 一共<b>五个视图</b>（{@link View}），切视图只换内容、<b>不重开界面</b>：
 * <pre>
 *   HOME（主菜单，第一页）：
 *     第 2 行： [💎 掉落物] slot11    [📘 回收站] slot13    [🥚 生物] slot15
 *              slot10/12/14/16 用灰色玻璃板隔开
 *     其余行：灰色玻璃板填充
 *
 *   BAG（掉落物，原垃圾桶）：
 *     slot 0..44  = 桶里的物品（每页 45 格，按物品种类合并，每种最多占 2 格）
 *     slot 45 = [◀ 上一页]   slot 47 = [已领取记录]   slot 49 = [第 X/Y 页]   slot 53 = [▶ 下一页]
 *
 *   CLAIMS（已领取记录）：
 *     slot 0..44  = 历史记录（最新在前）
 *     slot 45 = [◀ 上一页]   slot 47 = [返回掉落物]   slot 49 = [页码]   slot 53 = [▶ 下一页]
 *
 *   MOBS（生物：上一轮被清掉的敌对生物，一只一个怪物蛋）：
 *     slot 0..44  = 怪物蛋（名字写着实体 ID + 这轮清了几只）
 *     slot 45 = [◀ 上一页]   slot 47 = [查看白名单]   slot 49 = [页码]   slot 53 = [▶ 下一页]
 *
 *   MOB_WHITELIST（生物白名单：谁把哪个生物加进了"以后不清"名单）：
 *     slot 0..44  = 怪物蛋（名字写着 ID + 谁加的 + 时间）
 *     slot 45 = [◀ 上一页]   slot 47 = [返回生物]   slot 49 = [页码]   slot 53 = [▶ 下一页]
 * </pre>
 * 控制栏的点按由 {@link SherryBagMenu#clicked} 拦截并切视图/翻页（点它不会把按钮拿走）；
 * 非 BAG 视图里连数据格 (0~44) 也一律取不走东西（那是展示/操作按钮，不是物品）。
 * <p>
 * 重要：这是<b>服务端</b>虚拟容器，界面用的是原版箱子界面（MenuType.GENERIC_9x6），
 * 没装本 mod 的客户端也能正常显示 —— 绝不能注册自定义 MenuType 或客户端界面。
 */
public class SherryBagContainer implements Container {

    /** 装物品的区域：每页 45 格（箱子的前 5 行） */
    public static final int BAG_SLOTS = SherryBag.SLOTS_PER_PAGE;
    /** 控制栏第一格（箱子第 6 行的第 1 格） */
    public static final int CONTROL_FIRST = BAG_SLOTS;
    /** 容器总格数（含控制栏）—— 菜单必须有 54 个容器槽，客户端才会用箱子界面画出来 */
    public static final int CONTAINER_SIZE = 54;
    /** 控制栏：上一页 */
    public static final int CONTROL_PREV = 45;
    /** 控制栏：切视图按钮（每个视图含义不同，见类注释） */
    public static final int CONTROL_SWITCH = 47;
    /** 控制栏：页码显示 */
    public static final int CONTROL_PAGE = 49;
    /** 控制栏：下一页 */
    public static final int CONTROL_NEXT = 53;

    /** 主菜单里的按钮位置 */
    public static final int HOME_ITEM_BUTTON = 11;
    /** 主菜单中间的书（标题/信息） */
    public static final int HOME_TITLE = 13;
    /** 主菜单里的「生物」按钮 */
    public static final int HOME_MOB_BUTTON = 15;

    /** 确认页：中间的示例/目标图标（鸡蛋或刷怪蛋） */
    public static final int CONFIRM_TARGET = 22;
    /** 确认页：左边绿色 —— 确认 */
    public static final int CONFIRM_OK = 20;
    /** 确认页：右边红色 —— 取消 */
    public static final int CONFIRM_CANCEL = 24;

    /** 容器的视图 */
    public enum View {
        /** 主菜单：掉落物 / 生物 两个入口 */
        HOME,
        /** 掉落物本体：这一轮扫到的掉落物 */
        BAG,
        /** 已领取记录：历史上谁从这里拿走了什么 */
        CLAIMS,
        /** 生物：上一轮被清掉的敌对生物（一只一个蛋） */
        MOBS,
        /** 生物白名单：谁把哪个生物加进了"以后不清"名单 */
        MOB_WHITELIST,
        /** 独立确认页：灰玻璃围一圈 + 中间分割线 + 左绿确认 / 右红取消 */
        CONFIRM
    }

    /** 当前视图（默认主菜单） */
    private View view = View.HOME;

    /** 确认页要操作的实体 ID；非 CONFIRM 视图时为 null */
    private String confirmEntityId;
    /** 确认页：true = 从白名单移除；false = 加入白名单 */
    private boolean confirmRemove;
    /** 确认页取消/执行完之后回到哪个视图 */
    private View confirmReturn = View.MOBS;

    /** 页码，0 基；翻页/切视图时会改这个值（菜单不会重新打开，只把内容同步过去） */
    private int page;

    private final ItemStack prevButton;
    private final ItemStack nextButton;
    private final ItemStack filler;
    /** 主菜单的「掉落物」按钮（钻石） */
    private final ItemStack itemButton;
    /** 主菜单的「生物」按钮（刷怪蛋） */
    private final ItemStack mobButton;
    /** BAG 视图的「已领取记录」按钮 */
    private final ItemStack claimsButton;
    /** CLAIMS 视图的「返回掉落物」按钮 */
    private final ItemStack backToBagButton;
    /** MOBS 视图的「查看白名单」按钮 */
    private final ItemStack whitelistButton;
    /** MOB_WHITELIST 视图的「返回生物」按钮 */
    private final ItemStack backToMobsButton;

    /**
     * @param page 页码，0 基（0 = 第 1 页）
     */
    public SherryBagContainer(int page) {
        this.page = Math.max(0, page);
        this.prevButton = named(Items.ARROW, "§e◀ 上一页");
        this.nextButton = named(Items.SPECTRAL_ARROW, "§e下一页 ▶");
        this.filler = named(Items.GRAY_STAINED_GLASS_PANE, "§7");
        this.itemButton = named(Items.DIAMOND, "§b掉落物");
        this.mobButton = named(Items.ZOMBIE_SPAWN_EGG, "§a生物");
        this.claimsButton = named(Items.WRITABLE_BOOK, "§e已领取记录");
        this.backToBagButton = named(Items.CHEST, "§e返回掉落物");
        this.whitelistButton = named(Items.BOOK, "§e查看白名单");
        this.backToMobsButton = named(Items.CHEST, "§e返回生物");
    }

    private static ItemStack named(Item item, String name) {
        ItemStack stack = new ItemStack(item);
        stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    /** 设置显示名（1.20.1 用 setHoverName；NeoForge 1.21 那份改成组件制）。 */
    private static void setName(ItemStack stack, Component name) {
        stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, name);
    }

    /** 给图标加一行灰字说明（可多次调用，逐行往下加）。1.21 用组件制 ItemLore。 */
    private static ItemStack withLore(ItemStack stack, String line) {
        var lore = stack.get(net.minecraft.core.component.DataComponents.LORE);
        var next = lore == null
                ? new net.minecraft.world.item.component.ItemLore(java.util.List.of(
                        net.minecraft.network.chat.Component.literal(line)))
                : lore.withLineAdded(net.minecraft.network.chat.Component.literal(line));
        stack.set(net.minecraft.core.component.DataComponents.LORE, next);
        return stack;
    }

    /** 当前视图。 */
    public View getView() {
        return view;
    }

    /**
     * 换视图（由菜单在玩家点按钮时调用）。
     * <p>
     * 只是把 {@link #getItem(int)} 的取数来源换一个，容器格子数不变，所以界面不用重开。
     * 换视图时页码归零（每个视图各数各的页）。
     */
    public void setView(View view) {
        this.view = view == null ? View.HOME : view;
        this.page = 0;
    }

    /** 当前页码（0 基）。 */
    public int getPage() {
        // 排布是随拿随变的：一个种类被拿光就会腾出格子，页数跟着变少。
        // 这里往外报之前先夹一下（并且把夹过的值记回去），免得界面停在"已经不存在的第 5 页"上。
        page = switch (view) {
            case CLAIMS -> Math.max(0, Math.min(page, Math.max(0, SherryClaimLog.pageCount() - 1)));
            case MOBS -> MobSweepRecord.clampPage(page);
            case MOB_WHITELIST -> SweepMobWhitelist.clampPage(page);
            case CONFIRM -> 0;
            default -> SherryBag.clampPage(page);
        };
        return page;
    }

    /** 换页（由菜单在玩家点箭头时调用）。 */
    public void setPage(int page) {
        this.page = Math.max(0, page);
    }

    /** 这一页的第一格在对应数据里的下标。 */
    private int base() {
        return getPage() * BAG_SLOTS;
    }

    /** 显示格（0~44）在垃圾桶显示排布里的下标 —— 取物 / 回写都从这里走。 */
    public int displayIndex(int slot) {
        return base() + slot;
    }

    /** 只有掉落物本体视图才允许"取东西"。 */
    public boolean isTakingView() {
        return view == View.BAG;
    }

    /** 主菜单里被点的是哪个按钮（不是主菜单/不是按钮位置返回 null）。 */
    public View homeButtonTarget(int slot) {
        if (view != View.HOME) {
            return null;
        }
        if (slot == HOME_ITEM_BUTTON) {
            return View.BAG;
        }
        if (slot == HOME_MOB_BUTTON) {
            return View.MOBS;
        }
        return null;
    }

    /**
     * 第 slot 格（0~44）现在是不是"省略格"（同一类物品的第 2 格，里面是"剩下那些"的入口）。
     * <p>
     * 它的 stack 是现做的虚栈，改了不影响桶里的真实数据，所以 {@link SherryBagMenu} 会拦下
     * 对它的点击，自己兑现"给一整组"。非掉落物视图里不是数据格，一律 false。
     */
    public boolean isOmittedSlot(int slot) {
        return view == View.BAG && slot >= 0 && slot < BAG_SLOTS && SherryBag.isOmitted(base() + slot);
    }

    @Override
    public int getContainerSize() {
        return CONTAINER_SIZE;
    }

    @Override
    public boolean isEmpty() {
        // 只看装东西的那 45 格（控制栏永远摆着按钮）
        for (int slot = 0; slot < BAG_SLOTS; slot++) {
            if (!getItem(slot).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public ItemStack getItem(int slot) {
        if (slot < 0 || slot >= CONTAINER_SIZE) {
            return ItemStack.EMPTY;
        }
        return switch (view) {
            case HOME -> homeIcon(slot);
            case BAG -> bagIcon(slot);
            case CLAIMS -> claimsIcon(slot);
            case MOBS -> mobsIcon(slot);
            case MOB_WHITELIST -> whitelistIcon(slot);
            case CONFIRM -> confirmIcon(slot);
        };
    }

    // ==================== CONFIRM（独立确认页） ====================

    /**
     * 打开确认页：灰色玻璃板围一圈，中间是「分割线」，左边绿色确认、右边红色取消。
     * <p>
     * 玩家在「生物」页左键点一个蛋（或管理员在白名单页点蛋）就会跳到这里，
     * 必须再点一次绿/红才生效 —— 相当于"两步确认"，但视觉上更明确、不会误点。
     *
     * @param entityId 要操作哪种生物
     * @param remove   true = 从白名单移除；false = 加入白名单
     * @param returnTo 点取消/确认完之后回到哪个视图
     */
    public void openConfirm(String entityId, boolean remove, View returnTo) {
        this.confirmEntityId = entityId;
        this.confirmRemove = remove;
        this.confirmReturn = returnTo == null ? View.MOBS : returnTo;
        this.view = View.CONFIRM;
        this.page = 0;
    }

    /** 关闭确认页，回到进入前的视图。 */
    public void closeConfirm() {
        this.confirmEntityId = null;
        this.view = this.confirmReturn;
        this.page = 0;
    }

    /** 确认页要操作的实体 ID（非确认页返回 null）。 */
    public String confirmEntityId() {
        return confirmEntityId;
    }

    /** 确认页：是不是"移除白名单"操作。 */
    public boolean confirmIsRemove() {
        return confirmRemove;
    }

    /**
     * 确认页布局：<b>整屏铺灰玻璃板</b>，只在中间一行留三个位置 ——
     * 左边第 20 格绿色「确认」、中间第 22 格目标图标（示例）、右边第 24 格红色「取消」。
     */
    private ItemStack confirmIcon(int slot) {
        if (slot == CONFIRM_TARGET) {
            String id = confirmEntityId == null ? "" : confirmEntityId;
            ItemStack icon = eggOf(id);
            setName(icon, hitName(id));
            withLore(icon, confirmRemove ? "§c即将：从白名单移除" : "§a即将：加入白名单");
            withLore(icon, "§8" + id);
            if (!confirmRemove) {
                withLore(icon, "§e确认后会在你脚下生成 1 只这种生物");
                withLore(icon, "§7并让它以后不再被清理");
            } else {
                withLore(icon, "§e确认后这种生物会重新被自动清理");
            }
            return icon;
        }

        if (slot == CONFIRM_OK) {
            ItemStack ok = named(Items.LIME_STAINED_GLASS_PANE, "§a✔ 确认");
            withLore(ok, confirmRemove ? "§7点这里，真的从白名单移除" : "§7点这里，加入白名单并生成一只");
            withLore(ok, "§8点了就生效");
            return ok;
        }

        if (slot == CONFIRM_CANCEL) {
            ItemStack no = named(Items.RED_STAINED_GLASS_PANE, "§c✖ 取消");
            withLore(no, "§7点这里：什么都不做，返回上一页");
            return no;
        }

        // 其它所有格子：灰玻璃板（不响应点击）
        return filler.copy();
    }

    // ==================== HOME ====================

    private ItemStack homeIcon(int slot) {
        if (slot == HOME_ITEM_BUTTON) {
            ItemStack btn = itemButton.copy();
            withLore(btn, "§7点这里查看被清掉的掉落物");
            withLore(btn, "§7（" + SherryBag.size() + " 格 / " + SherryBag.totalCount() + " 个）");
            return btn;
        }
        if (slot == HOME_MOB_BUTTON) {
            ItemStack btn = mobButton.copy();
            withLore(btn, "§7点这里查看本轮被清掉的敌对生物");
            withLore(btn, "§7（" + MobSweepRecord.size() + " 种）");
            return btn;
        }
        if (slot == HOME_TITLE) {
            ItemStack book = named(Items.BOOK, "§f回收站");
            withLore(book, "§7左边 = 掉落物（钻石）");
            withLore(book, "§7右边 = 生物（刷怪蛋）");
            withLore(book, "§8被清掉的东西只保留到下一轮");
            return book;
        }
        return filler.copy();
    }

    // ==================== BAG ====================

    private ItemStack bagIcon(int slot) {
        if (slot < BAG_SLOTS) {
            // 一个种类固定 1 格；格子里显示"一组"，总共多少写在页码栏
            return SherryBag.getDisplay(base() + slot);
        }
        return switch (slot) {
            case CONTROL_PREV -> prevButton.copy();
            case CONTROL_SWITCH -> claimsButton.copy();
            case CONTROL_PAGE -> pageLabel();
            case CONTROL_NEXT -> nextButton.copy();
            default -> filler.copy();
        };
    }

    // ==================== CLAIMS ====================

    private ItemStack claimsIcon(int slot) {
        if (slot < BAG_SLOTS) {
            return claimIcon(slot);
        }
        return switch (slot) {
            case CONTROL_PREV -> prevButton.copy();
            case CONTROL_SWITCH -> backToBagButton.copy();
            case CONTROL_PAGE -> claimPageLabel();
            case CONTROL_NEXT -> nextButton.copy();
            default -> filler.copy();
        };
    }

    // ==================== MOBS ====================

    private ItemStack mobsIcon(int slot) {
        if (slot < BAG_SLOTS) {
            return mobEgg(base() + slot);
        }
        return switch (slot) {
            case CONTROL_PREV -> prevButton.copy();
            case CONTROL_SWITCH -> whitelistButton.copy();
            case CONTROL_PAGE -> mobPageLabel();
            case CONTROL_NEXT -> nextButton.copy();
            default -> filler.copy();
        };
    }

    // ==================== MOB_WHITELIST ====================

    private ItemStack whitelistIcon(int slot) {
        if (slot < BAG_SLOTS) {
            return whitelistEgg(base() + slot);
        }
        return switch (slot) {
            case CONTROL_PREV -> prevButton.copy();
            case CONTROL_SWITCH -> backToMobsButton.copy();
            case CONTROL_PAGE -> whitelistPageLabel();
            case CONTROL_NEXT -> nextButton.copy();
            default -> filler.copy();
        };
    }

    /**
    /**
     * 一个"怪物蛋"：<b>优先用这种生物自己的刷怪蛋物品</b>（僵尸蛋显示僵尸、苦力怕蛋显示苦力怕），
     * 拿不到真正的蛋（mod 生物没注册刷怪蛋）才退回僵尸蛋当占位。
     * <p>
     * 名字用<b>中文译名</b>（{@link net.minecraft.world.entity.EntityType#getDescription()}，
     * 是 translatable 组件，客户端按自己的语言翻），ID 放在灰字里方便抄配置。
     */
    private ItemStack mobEgg(int index) {
        MobSweepRecord.Hit hit = MobSweepRecord.get(index);
        if (hit == null) {
            return ItemStack.EMPTY;
        }
        ItemStack egg = eggOf(hit.id());
        setName(egg, hitName(hit.id()));
        withLore(egg, "§7本轮被清：§c" + hit.count() + " §7只");
        withLore(egg, "§8" + hit.id());
        if (hit.vanilla()) {
            withLore(egg, "§c原版生物，普通玩家不能加白名单");
            withLore(egg, "§7（OP 可以加）");
        } else if (SweepMobWhitelist.contains(hit.id())) {
            withLore(egg, "§a已在白名单里");
        } else {
            withLore(egg, "§e点一下 → 加入白名单");
            withLore(egg, "§7（会确认两次，确认后在你脚下生成一只）");
        }
        return egg;
    }

    /** 白名单里的一条：同样的蛋图标 + 中文名 + 谁加的 + 时间。 */
    private ItemStack whitelistEgg(int index) {
        SweepMobWhitelist.Entry entry = SweepMobWhitelist.get(index);
        if (entry == null) {
            return ItemStack.EMPTY;
        }
        ItemStack egg = eggOf(entry.entity());
        setName(egg, hitName(entry.entity()));
        withLore(egg, "§7白名单 §7— §b" + entry.by() + " §7@ " + entry.timeText());
        withLore(egg, "§8" + entry.entity());
        withLore(egg, "§7加过之后，这种生物不会再被清理");
        return egg;
    }

    /**
     * 拿这种生物<b>自己的刷怪蛋物品</b>；没有就退回僵尸蛋（占位）。
     * <p>
     * {@code SpawnEggItem.byId} 在 1.20.1 收 {@code EntityType<?>}，
     * 1.21 改成只收 {@code EntityType<? extends Mob>}，泛型不兼容 → 这里用通配调用，
     * 两个版本都能编过。
     */
    private static ItemStack eggOf(String entityId) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(entityId);
            if (rl != null) {
                var type = BuiltInRegistries.ENTITY_TYPE.get(rl);
                if (type != null) {
                    var eggItem = net.minecraft.world.item.SpawnEggItem.byId(type);
                    if (eggItem != null) {
                        return new ItemStack(eggItem);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 拿不到真蛋就降级，不影响界面
        }
        return new ItemStack(Items.ZOMBIE_SPAWN_EGG);
    }

    /**
     * 显示用的名字组件（<b>中文</b>）：优先用实体类型的 translatable 描述，
     * 客户端会按语言翻成"僵尸 / 苦力怕 / 奈特利巨兽"这种；拿不到就退回 ID 的后半段。
     */
    private static Component hitName(String entityId) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(entityId);
            if (rl != null) {
                var type = BuiltInRegistries.ENTITY_TYPE.get(rl);
                if (type != null) {
                    Component desc = type.getDescription();
                    if (desc != null) {
                        return desc;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 降级
        }
        int idx = entityId.indexOf(':');
        return Component.literal(idx < 0 ? entityId : entityId.substring(idx + 1));
    }

    /** 主菜单/掉落物视图的页码格（顺便写清楚总共有多少种、多少个）。 */
    private ItemStack pageLabel() {
        int pages = Math.max(1, SherryBag.pageCount());
        ItemStack paper = named(Items.PAPER, "§e第 " + (getPage() + 1) + "/" + pages + " 页");
        withLore(paper, "§7共 §f" + SherryBag.displaySlots() + " §7种 · §f" + SherryBag.totalCount() + " §7个");
        withLore(paper, "§8一个种类只占 1 格");
        withLore(paper, "§8点一次拿一组（shift 也是一组）");
        return paper;
    }

    /** 已领取记录视图的页码格。 */
    private ItemStack claimPageLabel() {
        int pages = Math.max(1, SherryClaimLog.pageCount());
        return named(Items.PAPER, "§e已领取记录 第 " + (getPage() + 1) + "/" + pages + " 页");
    }

    /** 生物视图的页码格。 */
    private ItemStack mobPageLabel() {
        int pages = Math.max(1, MobSweepRecord.pageCount());
        return named(Items.PAPER, "§e生物 第 " + (getPage() + 1) + "/" + pages + " 页");
    }

    /** 白名单视图的页码格。 */
    private ItemStack whitelistPageLabel() {
        int pages = Math.max(1, SweepMobWhitelist.pageCount());
        return named(Items.PAPER, "§e生物白名单 第 " + (getPage() + 1) + "/" + pages + " 页");
    }

    /**
     * 把一条领取记录变成"当时被拿走的那个物品"本身（图标还是那个物品）。
     * <p>
     * 名字用 {@code setHoverName} 写上去：{@code §f<物品名> §7— §b<玩家名> §7@ <时间>}。
     */
    private ItemStack claimIcon(int slot) {
        SherryClaimLog.Entry entry = SherryClaimLog.get(base() + slot);
        if (entry == null) {
            return ItemStack.EMPTY;
        }
        ItemStack icon = entry.stack().copy();
        MutableComponent name = Component.literal("§f").append(entry.stack().getHoverName());
        if (icon.getCount() > 1) {
            name.append(Component.literal(" §7×" + icon.getCount()));
        }
        name.append(Component.literal(" §7— §b" + entry.player() + " §7@ " + entry.timeText()));
        icon.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, name);
        return icon;
    }

    @Override
    public ItemStack removeItem(int slot, int amount) {
        // 只有掉落物本体视图能取东西；其它视图（主菜单/记录/生物/白名单）一个都不许拿走
        if (view != View.BAG || slot < 0 || slot >= BAG_SLOTS) {
            return ItemStack.EMPTY;
        }
        return SherryBag.takeDisplay(base() + slot, amount);
    }

    @Override
    public ItemStack removeItemNoUpdate(int slot) {
        if (view != View.BAG || slot < 0 || slot >= BAG_SLOTS) {
            return ItemStack.EMPTY;
        }
        return SherryBag.takeDisplay(base() + slot, Integer.MAX_VALUE);
    }

    @Override
    public void setItem(int slot, ItemStack stack) {
        // 非掉落物视图一律忽略（绝不能把展示用的图标盖回去）
        if (view != View.BAG || slot < 0 || slot >= BAG_SLOTS) {
            return;
        }
        // 原版拿整格时会用 setByPlayer(EMPTY) 通知容器（比如按数字键换进快捷栏）；
        // 一个显示格不再等于一份真实数据（省略格是虚的），所以交给 SherryBag 按"显示排布"处理。
        SherryBag.setDisplay(base() + slot, stack);
    }

    /** 玩家只能取、不能往桶里塞。 */
    @Override
    public boolean canPlaceItem(int slot, ItemStack stack) {
        return false;
    }

    /**
     * 一格最多放多少：桶里的 stack 一律不超过 64（跟 {@link SherryBag} 里"一组的量"一致）。
     */
    @Override
    public int getMaxStackSize() {
        return 64;
    }

    @Override
    public boolean stillValid(Player player) {
        return true;
    }

    /** 数据都在内存里，不需要额外保存。 */
    @Override
    public void setChanged() {
        // 无需持久化
    }

    /** 见 {@link SherryBagContainer} 类注释：界面流程不会调用它。 */
    @Override
    public void clearContent() {
        // 故意留空
    }

    // ==================== 供菜单/指令用的查询 ====================

    /** 当前视图下"能点的数据格"里，第 index 个（0 基）是什么——MOBS 视图返回被清记录，白名单视图返回白名单条目。 */
    public MobSweepRecord.Hit mobHitAt(int displayIndex) {
        return MobSweepRecord.get(displayIndex);
    }

    /** 白名单条目（按显示下标）。 */
    public SweepMobWhitelist.Entry whitelistEntryAt(int displayIndex) {
        return SweepMobWhitelist.get(displayIndex);
    }

    /** 给日志/诊断：当前视图的名字。 */
    public String viewName() {
        return switch (view) {
            case HOME -> "主菜单";
            case BAG -> "掉落物";
            case CLAIMS -> "已领取记录";
            case MOBS -> "生物";
            case MOB_WHITELIST -> "生物白名单";
            case CONFIRM -> "确认页";
        };
    }

    /** 把一页里的实体 ID 全列出来（诊断用）。 */
    public List<String> visibleMobIds() {
        List<String> ids = new ArrayList<>();
        if (view != View.MOBS) {
            return ids;
        }
        for (int i = 0; i < BAG_SLOTS; i++) {
            MobSweepRecord.Hit hit = MobSweepRecord.get(base() + i);
            if (hit == null) {
                break;
            }
            ids.add(hit.id());
        }
        return ids;
    }

    /** 实体 ID 是否可加白（原版生物只有 OP 能加）。 */
    public static boolean canWhitelist(String entityId, boolean operator) {
        if (entityId == null || entityId.isBlank()) {
            return false;
        }
        if (SweepMobWhitelist.contains(entityId)) {
            return false; // 已经在名单里，不需要重复加
        }
        if (SweepMobWhitelist.isVanilla(entityId)) {
            return operator;
        }
        return true;
    }

    /**
     * 实体 ID 对应的名字（<b>只能返回字符串</b>，给聊天栏/控制台提示用）。
     * <p>
     * ⚠️ 这里<b>不可能</b>拿到中文：服务端是 dedicated server，{@code Language} 表基本是空的，
     * {@code getDescription().getString()} 只会得到 {@code entity.minecraft.zombie} 这种 key。
     * 所以只能退化：取 key 的最后一段（{@code zombie}）或 ID 的尾段。
     * <p>
     * <b>界面里的蛋名是另一条路</b>：用的是 translatable 组件 {@link #hitName}，
     * 由<b>客户端</b>按自己的语言（中文/英文/其它）翻译，显示的才是真正的中文名。
     */
    public static String displayNameOf(String entityId) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(entityId);
            if (rl != null) {
                var type = BuiltInRegistries.ENTITY_TYPE.get(rl);
                if (type != null) {
                    String key = type.getDescriptionId();
                    // entity.minecraft.zombie → zombie
                    int dot = key.lastIndexOf('.');
                    if (dot >= 0 && dot + 1 < key.length()) {
                        return key.substring(dot + 1);
                    }
                    return key;
                }
            }
        } catch (Throwable ignored) {
            // 降级
        }
        int idx = entityId.indexOf(':');
        return idx < 0 ? entityId : entityId.substring(idx + 1);
    }
}
