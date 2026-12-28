package com.qqbridge.service;

import net.minecraft.network.chat.Component;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * 垃圾桶的"箱子界面"（服务端菜单）。
 * <p>
 * 关键：{@link #getType()} 用的是<b>原版箱子类型</b> {@link MenuType#GENERIC_9x6} ——
 * 客户端会按这个类型自己画一个原版 6 行箱子界面，所以：
 * <ul>
 *   <li>没装本 mod 的客户端也能正常显示；</li>
 *   <li>而服务端这边用的是我们自己的菜单对象，于是可以完全接管点击（翻页 / 切"已领取记录"视图）。</li>
 * </ul>
 * 槽位顺序必须跟原版 ChestMenu 的 6 行箱子<b>完全一致</b>（先 54 个容器槽，再 27 个背包槽，
 * 再 9 个快捷栏），否则客户端和服务端的 slot id 会对不上。
 * <p>
 * 控制栏用 {@code clicked} 拦截，不调 {@code super}，所以按钮拿不走；
 * 客户端虽然会本地预测一次，但服务端会按客户端上报的 changedSlots/carried 把差异纠正回来。
 * <p>
 * 数据格（0~44）用 {@link BagSlot}：玩家从这里把东西拿走时记一条
 * {@link SherryClaimLog}（"已领取记录"）。
 * <p>
 * ③ 数据格按<b>物品种类合并</b>排布（每个种类最多 2 格，见 {@link SherryBag}）：
 * 其中"省略格"里放的是现做的虚栈（改了不影响桶里的真实数据），所以对它的点击同样在
 * {@link #clicked} 里拦下来，自己兑现"给一整组"（{@link ItemStack#getMaxStackSize()} 个，
 * 不可堆叠的物品就是 1 个），并照常记一条已领取记录。
 */
public class SherryBagMenu extends AbstractContainerMenu {

    /** 箱子行数固定 6 行（54 格） */
    private static final int ROWS = 6;

    private final SherryBagContainer container;

    /**
     * 是否正在跑 {@link #quickMoveStack}。
     * <p>
     * shift 点击走的是 {@code quickMoveStack}，而 {@link Slot#onTake} 只在"普通拿取"
     * （原版 {@code Slot#safeTake}）里被调 —— 原版 shift 点击直接调 {@code moveItemStackTo}
     * 改数量，<b>不</b>经过 {@code onTake}。所以顺手点这条路由 {@code quickMoveStack} 自己按
     * "实际挪走的数量"记一条；这个标记让 {@link BagSlot#onTake} 别重复记。
     */
    private boolean quickMoving;

    public SherryBagMenu(int id, Inventory playerInventory, SherryBagContainer container) {
        super(MenuType.GENERIC_9x6, id);
        this.container = container;
        // 6 行箱子时原版的纵向偏移：(6-4)*18 = 36
        int yo = (ROWS - 4) * 18;

        // 1) 容器槽（54 格：前 45 格装物品，最后一行是控制栏）
        for (int row = 0; row < ROWS; row++) {
            for (int col = 0; col < 9; col++) {
                int slotIndex = col + row * 9;
                int x = 8 + col * 18;
                int y = 18 + row * 18;
                if (slotIndex >= SherryBagContainer.CONTROL_FIRST) {
                    this.addSlot(new ControlSlot(container, slotIndex, x, y));
                } else {
                    this.addSlot(new BagSlot(container, slotIndex, x, y));
                }
            }
        }
        // 2) 玩家背包 27 格
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                this.addSlot(new Slot(playerInventory, col + row * 9 + 9, 8 + col * 18, 103 + row * 18 + yo));
            }
        }
        // 3) 快捷栏 9 格
        for (int col = 0; col < 9; col++) {
            this.addSlot(new Slot(playerInventory, col, 8 + col * 18, 161 + yo));
        }
    }

    /**
     * 接管点击：
     * <ul>
     *   <li><b>已领取记录视图</b>：45=上一页、47=返回垃圾桶、53=下一页有反应，
     *       其余格子（含 0~44 的展示格）点击一律当"无效"，绝不调 {@code super}；</li>
     *   <li><b>垃圾桶视图</b>：控制栏（45~53）只用来翻页 / 切视图，绝不调 {@code super.clicked}
     *       （否则按钮会被玩家拿走）；</li>
     *   <li><b>省略格</b>（同一类物品的第 2 格）：给一整组，见 {@link #clickOmittedSlot}；</li>
     *   <li>其它槽位照常取物。</li>
     * </ul>
     * {@code slotId < 0}（点界面外）照常交给原版，免得影响"把光标上的东西丢出去"。
     */
    @Override
    public void clicked(int slotId, int button, ClickType clickType, Player player) {
        if (slotId < 0 || slotId >= SherryBagContainer.CONTAINER_SIZE) {
            super.clicked(slotId, button, clickType, player);
            return;
        }
        SherryBagContainer.View view = container.getView();
        // ---- 确认页：只有绿（确认）/ 红（取消）两个按钮有反应 ----
        if (view == SherryBagContainer.View.CONFIRM) {
            if (clickType != ClickType.PICKUP && clickType != ClickType.QUICK_MOVE) {
                return;
            }
            if (slotId == SherryBagContainer.CONFIRM_OK) {
                confirmAction(player);
            } else if (slotId == SherryBagContainer.CONFIRM_CANCEL) {
                container.closeConfirm();
                player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§7已取消，什么都没做"), true);
                this.broadcastChanges();
            }
            return;
        }
        // ---- 主菜单：只有两个入口按钮有反应 ----
        if (view == SherryBagContainer.View.HOME) {
            if (clickType == ClickType.PICKUP || clickType == ClickType.QUICK_MOVE) {
                SherryBagContainer.View target = container.homeButtonTarget(slotId);
                if (target != null) {
                    enterView(target, player);
                }
            }
            return;
        }
        // ---- 生物视图：点怪物蛋 = 加白名单（两道确认） ----
        if (view == SherryBagContainer.View.MOBS) {
            if (slotId >= SherryBagContainer.CONTROL_FIRST) {
                if (clickType == ClickType.PICKUP || clickType == ClickType.QUICK_MOVE) {
                    if (slotId == SherryBagContainer.CONTROL_PREV) {
                        turnPage(-1, player);
                    } else if (slotId == SherryBagContainer.CONTROL_NEXT) {
                        turnPage(1, player);
                    } else if (slotId == SherryBagContainer.CONTROL_SWITCH) {
                        enterView(SherryBagContainer.View.MOB_WHITELIST, player);
                    }
                }
                return;
            }
            if (clickType == ClickType.PICKUP || clickType == ClickType.QUICK_MOVE) {
                clickMobEgg(slotId, player);
            }
            return;
        }
        // ---- 生物白名单视图：翻页/返回；移除白名单【仅管理员】 ----
        if (view == SherryBagContainer.View.MOB_WHITELIST) {
            if (clickType != ClickType.PICKUP && clickType != ClickType.QUICK_MOVE) {
                return;
            }
            if (slotId >= SherryBagContainer.CONTROL_FIRST) {
                if (slotId == SherryBagContainer.CONTROL_PREV) {
                    turnPage(-1, player);
                } else if (slotId == SherryBagContainer.CONTROL_NEXT) {
                    turnPage(1, player);
                } else if (slotId == SherryBagContainer.CONTROL_SWITCH) {
                    enterView(SherryBagContainer.View.MOBS, player);
                }
                return;
            }
            clickWhitelistEntry(slotId, player);
            return;
        }
        // ---- 掉落物 / 已领取记录 ----
        boolean claimsView = view == SherryBagContainer.View.CLAIMS;
        if (claimsView || slotId >= SherryBagContainer.CONTROL_FIRST) {
            if (clickType == ClickType.PICKUP || clickType == ClickType.QUICK_MOVE) {
                if (slotId == SherryBagContainer.CONTROL_PREV) {
                    turnPage(-1, player);
                } else if (slotId == SherryBagContainer.CONTROL_NEXT) {
                    turnPage(1, player);
                } else if (slotId == SherryBagContainer.CONTROL_SWITCH) {
                    enterView(claimsView ? SherryBagContainer.View.BAG : SherryBagContainer.View.CLAIMS, player);
                }
            }
            return;
        }
        // ③ 桶里的数据格：一律由我们自己兑现（一次只给"一组"），不交给原版 ——
        // 原版会按"格子里的 stack"整堆挪，容易把补上来的下一格也一起带走。
        clickBagSlot(slotId, clickType, player);
    }

    /**
     * 左键点「生物」页里的怪物蛋 → <b>直接跳到独立确认页</b>（灰玻璃围一圈 + 分割线 + 左绿右红）。
     * <p>
     * 这里只做资格检查（是否已在白名单、原版生物是否 OP），真正的"加白 + 生成一只"
     * 要等玩家在确认页点绿色按钮才执行（见 {@link #confirmAction(Player)}）。
     */
    private void clickMobEgg(int slotId, Player player) {
        int index = container.displayIndex(slotId);
        MobSweepRecord.Hit hit = MobSweepRecord.get(index);
        if (hit == null) {
            return;
        }
        String id = hit.id();
        if (SweepMobWhitelist.contains(id)) {
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§7" + id + " §7已经在白名单里了"), true);
            return;
        }
        boolean op = player.hasPermissions(2);
        if (!SherryBagContainer.canWhitelist(id, op)) {
            if (SweepMobWhitelist.isVanilla(id)) {
                player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§c原版生物不能加白名单（只有管理员可以）"), true);
            } else {
                player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§c这个生物不能加白名单"), true);
            }
            return;
        }
        container.openConfirm(id, false, SherryBagContainer.View.MOBS);
        player.displayClientMessage(new net.minecraft.network.chat.TextComponent(
                "§e请确认：§7左边 §a绿色 §7= 确认，右边 §c红色 §7= 取消"), false);
        this.broadcastChanges();
    }

    /** 真正执行"加白 + 在脚下生成一只"。 */    private void finishWhitelist(Player player, String entityId) {
        String playerName = player.getGameProfile().getName();
        boolean added = SweepMobWhitelist.add(entityId, playerName);
        if (!added && !SweepMobWhitelist.contains(entityId)) {
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§c加白名单失败（写文件出错？看服务器日志）"), false);
            return;
        }
        // 生成一只（只在服务端做；菜单点击本来就是主线程）
        net.minecraft.resources.ResourceLocation rl =
                net.minecraft.resources.ResourceLocation.tryParse(entityId);
        net.minecraft.world.entity.EntityType<?> type =
                rl == null ? null : net.minecraftforge.registries.ForgeRegistries.ENTITIES.getValue(rl);
        boolean spawned = false;
        if (type != null && player.getLevel() instanceof net.minecraft.server.level.ServerLevel level) {
            net.minecraft.world.entity.Entity entity = type.create(level);
            if (entity != null) {
                entity.moveTo(player.getX(), player.getY(), player.getZ(), player.getYRot(), 0.0F);
                spawned = level.addFreshEntity(entity);
            }
        }
        if (added) {
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent(
                    "§a已把 §f" + entityId + " §a加入白名单"), false);
        } else {
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent(
                    "§7" + entityId + " 已经在白名单里了"), false);
        }
        player.displayClientMessage(new net.minecraft.network.chat.TextComponent(spawned
                ? "§a已在你脚下生成 1 只 §f" + SherryBagContainer.displayNameOf(entityId)
                : "§c生成失败（这个生物可能不支持直接生成），但白名单已加"), false);
        this.broadcastChanges();
    }

    /**
     * 左键点白名单里的蛋 → 跳到确认页（移除那种生物）。
     * <p>
     * <b>只有管理员（权限等级 2）能移除</b>：普通玩家点了只提示一句。
     */
    private void clickWhitelistEntry(int slotId, Player player) {
        int index = container.displayIndex(slotId);
        SweepMobWhitelist.Entry entry = SweepMobWhitelist.get(index);
        if (entry == null) {
            return;
        }
        String id = entry.entity();
        if (!player.hasPermissions(2)) {
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§c只有管理员能移除生物白名单"), true);
            return;
        }
        container.openConfirm(id, true, SherryBagContainer.View.MOB_WHITELIST);
        this.broadcastChanges();
    }

    /**
     * 确认页点了绿色按钮：按当前操作类型执行（加白+生成 / 从白名单移除），然后回到上一页。
     */
    private void confirmAction(Player player) {
        String id = container.confirmEntityId();
        if (id == null || id.isBlank()) {
            container.closeConfirm();
            this.broadcastChanges();
            return;
        }
        boolean remove = container.confirmIsRemove();
        if (remove) {
            if (!player.hasPermissions(2)) {
                player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§c只有管理员能移除生物白名单"), true);
                container.closeConfirm();
                this.broadcastChanges();
                return;
            }
            boolean removed = SweepMobWhitelist.remove(id);
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent(removed
                    ? "§a已把 §f" + id + " §a从白名单移除（以后会重新被清理）"
                    : "§7" + id + " 已经不在白名单里了"), false);
            container.closeConfirm();
            this.broadcastChanges();
            return;
        }
        container.closeConfirm();
        finishWhitelist(player, id);
    }


    /**
     * 桶里数据格的点击：<b>一次只给"一组"</b>（可堆叠物品一般 64、不可堆叠就是 1），
     * 不够一组就给剩下的。
     * <p>
     * 全在这里自己兑现、不交给原版，原因有两个：
     * <ul>
     *   <li>列表在取走后会立刻重排（后面的种类补上来），原版按格子里的 stack 整堆挪，
     *       容易把"补上来的下一格"也带走；</li>
     *   <li>方便保证"一次一组"这个规则对左键 / shift / 数字键 / 双击 / Q 全都一致。</li>
     * </ul>
     * 拿走的数量照常记一条 {@link SherryClaimLog}。
     */
    private void clickBagSlot(int slotId, ClickType clickType, Player player) {
        int index = container.displayIndex(slotId);
        switch (clickType) {
            case CLONE -> {
                // 创造模式中键：克隆一整组，但不动桶里（原版对普通格也是这个规矩）
                if (player.getAbilities().instabuild && this.getCarried().isEmpty()) {
                    ItemStack clone = SherryBag.peekGroup(index);
                    if (!clone.isEmpty()) {
                        this.setCarried(clone);
                        this.broadcastChanges();
                    }
                }
            }
            case THROW -> {
                // Q 键丢一整组：主动丢弃不算"被人拿走"，和普通格的 Q 键一个规矩（不记已领取记录）
                ItemStack got = SherryBag.takeGroup(index);
                if (!got.isEmpty()) {
                    player.drop(got, false);
                    this.broadcastChanges();
                }
            }
            case SWAP, QUICK_MOVE, PICKUP_ALL -> giveGroupToInventory(index, player);
            case PICKUP -> {
                // 光标上有东西 = 放不进桶里（桶里只出不进），当无效点击
                if (!this.getCarried().isEmpty()) {
                    return;
                }
                ItemStack got = SherryBag.takeGroup(index);
                if (!got.isEmpty()) {
                    this.setCarried(got);
                    recordTake(player, got);
                    this.broadcastChanges();
                }
            }
            default -> {
                // QUICK_CRAFT（拖拽）等其它点击方式：省略格不参与
            }
        }
    }

    /**
     * 把"一整组"直接收进玩家背包（shift 点击 / 数字键 / 双击收集都走这里）。
     * <p>
     * 背包放不下的部分<b>原样还回垃圾桶</b>（绝不丢在地上被下一轮扫地又清掉），
     * 实际收下的数量照常记一条已领取记录。
     */
    private void giveGroupToInventory(int index, Player player) {
        ItemStack got = SherryBag.takeGroup(index);
        if (got.isEmpty()) {
            return;
        }
        ItemStack full = got.copy(); // 记录用：含完整 NBT
        player.getInventory().add(got);
        int moved = full.getCount() - got.getCount();
        if (!got.isEmpty()) {
            SherryBag.addStack(got); // 装不下的还回桶里
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§7背包放不下，剩下的还留在垃圾桶里"), true);
        }
        if (moved > 0) {
            recordTake(player, withCount(full, moved));
        }
        this.broadcastChanges();
    }

    /**
     * 翻页：不重新开界面（会闪），只改页码再把新内容同步给客户端。
     * <p>
     * 客户端点击时会先本地预测一次（把按钮"拿"到光标上），但 1.20.1 的服务端在
     * {@code handleContainerClick} 里会把客户端预测的槽位/光标记为 remote 状态，
     * 接着 broadcast 一次把不一致的地方纠正回去 —— 所以我们拦下点击后，按钮和光标
     * 都会自动回到原位，不会留下幽灵物品。
     * <p>
     * 这里的 {@code broadcastChanges()} 在"服务端包处理中"（remote 更新被 suppress）时是空操作，
     * 包处理完原版还会再广播一次，新一页的内容照样会发过去。
     */
    private void turnPage(int delta, Player player) {
        int pages = currentPageCount();
        int target = container.getPage() + delta;
        if (target < 0) {
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§7已经是第一页了"), true);
            return;
        }
        if (target >= pages) {
            player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§7已经是最后一页了"), true);
            return;
        }
        container.setPage(target);
        this.broadcastChanges();
    }

    /** 当前视图有几页。 */
    private int currentPageCount() {
        return switch (container.getView()) {
            case CLAIMS -> Math.max(1, SherryClaimLog.pageCount());
            case MOBS -> Math.max(1, MobSweepRecord.pageCount());
            case MOB_WHITELIST -> Math.max(1, SweepMobWhitelist.pageCount());
            case HOME -> 1;
            case BAG -> Math.max(1, SherryBag.pageCount());
            case CONFIRM -> 1;
        };
    }

    /**
     * 进入某个视图：同样不重开界面，只换内容 + {@link #broadcastChanges()}。
     * <p>
     * 切过去时页码清零，免得在第 5 页点过去、对面只有 1 页时页码对不上。
     * 空视图给一条提示（但还是让进去，玩家能看到"空的"比看不到更清楚）。
     */
    private void enterView(SherryBagContainer.View view, Player player) {
        switch (view) {
            case CLAIMS -> {
                if (SherryClaimLog.size() == 0) {
                    player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§7还没有人从回收站里拿过东西"), false);
                    return;
                }
            }
            case MOBS -> {
                if (MobSweepRecord.size() == 0) {
                    player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§7本轮还没有清掉任何敌对生物"), false);
                    return;
                }
            }
            case MOB_WHITELIST -> {
                if (SweepMobWhitelist.size() == 0) {
                    player.displayClientMessage(new net.minecraft.network.chat.TextComponent("§7生物白名单还是空的"), false);
                    return;
                }
            }
            default -> {
            }
        }
        container.setView(view);
        container.setPage(0);
        this.broadcastChanges();
    }

    /** 记一条"已领取记录"（stack 会是拷贝过的）。 */
    private static void recordTake(Player player, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        SherryClaimLog.record(player.getGameProfile().getName(), stack.copy());
    }

    /** 双击收集（PICKUP_ALL）只在掉落物视图可用；桶里的数据格统一走 {@link #clickBagSlot}，不进原版收集循环。 */
    @Override
    public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
        if (!container.isTakingView()) {
            return false;
        }
        if (slot.index < SherryBagContainer.BAG_SLOTS) {
            return false;
        }
        return slot.index < SherryBagContainer.CONTROL_FIRST && super.canTakeItemForPickAll(stack, slot);
    }

    /**
     * Shift 点击：
     * <ul>
     *   <li>记录/生物视图 → 容器里的格子直接返回空（展示格不许动）；</li>
     *   <li>控制栏 → 直接返回空，不许把按钮挪走；</li>
     *   <li>桶里的数据格 → <b>一次给一整组</b>（{@link #giveGroupToInventory}），不交给原版；</li>
     *   <li>玩家背包里的东西 → 桶只出不进，实际塞不进去。</li>
     * </ul>
     */
    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        if (index < 0 || index >= this.slots.size()) {
            return ItemStack.EMPTY;
        }
        if (index >= SherryBagContainer.CONTROL_FIRST && index < SherryBagContainer.CONTAINER_SIZE) {
            return ItemStack.EMPTY;
        }
        if (!container.isTakingView() && index < SherryBagContainer.CONTAINER_SIZE) {
            return ItemStack.EMPTY;
        }
        // 桶里的数据格：shift 点击也是"一次一组"。不能交给原版 ——
        // 它会按格子整堆挪，还可能把重排后补上来的下一格一起带走。
        if (index < SherryBagContainer.BAG_SLOTS) {
            giveGroupToInventory(container.displayIndex(index), player);
            return ItemStack.EMPTY;
        }
        Slot slot = this.slots.get(index);
        if (slot == null || !slot.hasItem()) {
            return ItemStack.EMPTY;
        }
        ItemStack stack = slot.getItem();
        ItemStack result = stack.copy();
        // 来源是桶数据格的话，等挪完按"实际挪走的数量"补一条记录
        boolean fromBag = index < SherryBagContainer.BAG_SLOTS;
        int before = fromBag ? stack.getCount() : 0;
        this.quickMoving = true;
        try {
            if (index < SherryBagContainer.CONTAINER_SIZE) {
                if (!this.moveItemStackTo(stack, SherryBagContainer.CONTAINER_SIZE, this.slots.size(), true)) {
                    return ItemStack.EMPTY;
                }
            } else {
                if (!this.moveItemStackTo(stack, 0, SherryBagContainer.BAG_SLOTS, false)) {
                    return ItemStack.EMPTY;
                }
            }
        } finally {
            this.quickMoving = false;
        }
        if (fromBag) {
            int moved = before - stack.getCount();
            if (moved > 0) {
                // result 是挪动前的整份拷贝，NBT 原样保留
                recordTake(player, withCount(result, moved));
            }
        }
        if (stack.isEmpty()) {
            slot.set(ItemStack.EMPTY);
        } else {
            slot.setChanged();
        }
        return result;
    }

    @Override
    public boolean stillValid(Player player) {
        return true;
    }

    /**
     * 控制栏专用槽位：只显示。
     */
    private static final class ControlSlot extends Slot {

        ControlSlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y);
        }

        @Override
        public boolean mayPickup(Player player) {
            return false;
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return false;
        }
    }

    /**
     * 数据格（0~44）专用槽位：拿东西时记一条"已领取记录"。
     * <p>
     * 已领取记录视图里这里是"存档展示"，一律不许拿（{@link #mayPickup} 直接 false）。
     */
    private final class BagSlot extends Slot {

        BagSlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y);
        }

        @Override
        public boolean mayPickup(Player player) {
            // 注意：这里的 container 是 Slot 自带的 protected 字段（类型 Container），
            // 要拿视图得走外层菜单的那个 SherryBagContainer 字段
            return SherryBagMenu.this.container.isTakingView();
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            // 桶只出不进（容器层的 canPlaceItem 也是 false）
            return false;
        }

        @Override
        public void onTake(Player player, ItemStack stack) {
            // 正常拿取走这里；shift 点击由 quickMoveStack 自己记（见 quickMoving 的注释），别记两次
            if (!quickMoving) {
                recordTake(player, stack);
            }
            super.onTake(player, stack);
        }
    }
    private static ItemStack withCount(ItemStack stack, int n) {
        ItemStack c = stack.copy();
        c.setCount(Math.max(0, n));
        return c;
    }
}