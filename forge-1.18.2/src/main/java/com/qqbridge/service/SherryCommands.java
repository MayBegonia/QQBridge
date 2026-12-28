package com.qqbridge.service;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.qqbridge.QQBridgeMod;
import com.qqbridge.config.ModConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.List;

/**
 * 垃圾桶的开关指令（v1.7.0）：
 * <pre>
 *   /垃圾桶 [页码]      打开垃圾桶，翻页取回被扫掉的掉落物（页码从 1 开始，默认 1）
 *                       别名：/大胃袋、/trash、/openTIGA_
 *   /扫地               仅 OP：立刻清理掉落物 + 敌对生物（两套计时器都归零）
 *                       别名：/sweep、/清理、/清怪
 *   /扫地 掉落物        仅 OP：只清掉落物（只归零掉落物计时器）
 *   /扫地 生物          仅 OP：只清敌对生物（只归零生物计时器）
 *   /扫地 列表          仅 OP：列出当前加载的敌对生物、哪些会被清、哪些被保护
 * </pre>
 * 界面用的是<b>原版箱子界面</b>（{@link SherryBagMenu} 复用 MenuType.GENERIC_9x6），
 * 不注册任何自定义 MenuType，所以没装本 mod 的客户端也能正常显示、正常取东西；
 * 翻页靠界面最后一行的 ◀ ▶ 箭头（点物品），页码参数只是快捷方式。
 * 界面第 47 格的「已领取记录」按钮能切到"谁从这里拿走了什么"的历史视图
 * （见 {@link SherryClaimLog}）。
 */
@Mod.EventBusSubscriber(modid = QQBridgeMod.MOD_ID)
public class SherryCommands {

    /** 一个指令名的所有写法（主名 + 中英文别名） */
    private static final String[] NAMES = {"回收站", "垃圾桶", "trash"};

    /** 手动清理的指令名（主名 + 英文/中文别名） */
    private static final String[] SWEEP_NAMES = {"扫地", "sweep", "清理", "清怪"};

    @SubscribeEvent
    public static void onRegister(RegisterCommandsEvent event) {
        var d = event.getDispatcher();
        // 不设置 requires → 任何玩家（含非 OP）都能用
        for (String name : NAMES) {
            d.register(Commands.literal(name)
                    .executes(ctx -> open(ctx, 1))
                    .then(Commands.argument("页码", IntegerArgumentType.integer(1))
                            .executes(ctx -> open(ctx, IntegerArgumentType.getInteger(ctx, "页码")))));
        }
        // 手动清理：仅 OP（权限等级 2，和 UtilityCommands 的隐身指令一个写法）
        for (String name : SWEEP_NAMES) {
            d.register(Commands.literal(name)
                    .requires(src -> src.hasPermission(2))
                    .executes(SherryCommands::sweepAll)
                    .then(Commands.literal("掉落物")
                            .executes(ctx -> sweepKind(ctx, SweepService.Kind.ITEM)))
                    .then(Commands.literal("物品")
                            .executes(ctx -> sweepKind(ctx, SweepService.Kind.ITEM)))
                    .then(Commands.literal("生物")
                            .executes(ctx -> sweepKind(ctx, SweepService.Kind.MOB)))
                    .then(Commands.literal("怪物")
                            .executes(ctx -> sweepKind(ctx, SweepService.Kind.MOB)))
                    .then(Commands.literal("列表")
                            .executes(SherryCommands::listMobs))
                    .then(Commands.literal("白名单移除")
                            .then(Commands.argument("实体ID", com.mojang.brigadier.arguments.StringArgumentType.string())
                                    .executes(SherryCommands::removeWhitelist))));
        }
    }

    /** 当前配置（可能为 null：服务器还没启动完）。 */
    private static ModConfig config() {
        QQBridgeMod mod = QQBridgeMod.instance();
        return mod == null ? null : mod.config();
    }

    /**
     * {@code /扫地} —— 立刻手动清一次（掉落物 + 敌对生物，仅 OP）。
     * <p>
     * 指令本身就是<b>服务器主线程</b>，所以直接调 {@link SweepService#sweepNow(MinecraftServer)}
     * （要删实体，绝不能另开线程）。{@code sweepEnabled = false} 时只回一句提示，什么都不清。
     * <p>
     * 手动也算一次清理：{@link SweepService#sweepNow(MinecraftServer)} 里会把两套计时的进度归零，
     * 所以回执里顺带说明"下次自动清理已重新计时"。
     */
    private static int sweepAll(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        ModConfig cfg = config();
        if (cfg != null && !cfg.sweepEnabled) {
            src.sendFailure(new net.minecraft.network.chat.TextComponent("§c垃圾桶（自动清理）当前是关闭的（sweepEnabled=false），已忽略"));
            return 0;
        }
        SweepService.sweepNow(src.getServer());
        src.sendSuccess(new net.minecraft.network.chat.TextComponent("§a垃圾桶开工了（手动清理：掉落物 + 敌对生物），自动清理已重新计时"), false);
        return 1;
    }

    /** {@code /扫地 掉落物} 或 {@code /扫地 生物} —— 只清其中一类。 */
    private static int sweepKind(CommandContext<CommandSourceStack> ctx, SweepService.Kind kind) {
        CommandSourceStack src = ctx.getSource();
        ModConfig cfg = config();
        if (cfg != null && !cfg.sweepEnabled) {
            src.sendFailure(new net.minecraft.network.chat.TextComponent("§c垃圾桶（自动清理）当前是关闭的（sweepEnabled=false），已忽略"));
            return 0;
        }
        if (kind == SweepService.Kind.MOB && cfg != null
                && (cfg.sweepMobIntervalMinutes == null || cfg.sweepMobIntervalMinutes <= 0)) {
            src.sendFailure(new net.minecraft.network.chat.TextComponent("§c配置里敌对生物清理已关闭（sweepMobIntervalMinutes <= 0），已忽略"));
            return 0;
        }
        SweepService.sweepNow(src.getServer(), kind);
        src.sendSuccess(new net.minecraft.network.chat.TextComponent("§a已手动清理" + kind.label + "，对应自动清理已重新计时"), false);
        return 1;
    }

    /**
     * {@code /扫地 白名单移除 <实体ID>} —— 从生物白名单里删掉一个（仅 OP）。
     * <p>
     * 界面里也能删（点白名单的蛋两次），这条是指令兜底，方便控制台/日志里批量处理。
     */
    private static int removeWhitelist(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        String id = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "实体ID").trim();
        boolean removed = SweepMobWhitelist.remove(id);
        if (removed) {
            src.sendSuccess(new net.minecraft.network.chat.TextComponent("§a已从生物白名单移除 §f" + id + " §7（以后会重新被清理）"), true);
            return 1;
        }
        src.sendFailure(new net.minecraft.network.chat.TextComponent("§c白名单里没有 §f" + id));
        return 0;
    }

    /**
     * {@code /扫地 列表} —— 列出当前加载的敌对生物，标出哪些会被清、哪些被保护。
     * <p>
     * 给"想保某个 mod 的 boss"用的体检表：看到某行标着"会被清理"但其实是 boss，
     * 就把它的实体 ID 抄进 {@code sweepKeepEntities}。
     */
    private static int listMobs(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        MinecraftServer srv = src.getServer();
        List<String> lines = SweepService.listHostileEntities(srv);
        for (String line : lines) {
            src.sendSuccess(new net.minecraft.network.chat.TextComponent(line), false);
        }
        return lines.size();
    }

    /** 打开主菜单。 */
    private static int open(CommandContext<CommandSourceStack> ctx, int page) {
        ServerPlayer player;
        try {
            player = ctx.getSource().getPlayerOrException();
        } catch (CommandSyntaxException e) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent("该指令只能由游戏内玩家使用"));
            return 0;
        }
        // 主菜单永远能打开（即使两边都是空的）；带页码时直接进"掉落物"的第 N 页，方便老用法
        SherryBagContainer container = new SherryBagContainer(0);
        if (page > 1) {
            if (SherryBag.isEmpty()) {
                com.qqbridge.service.Compat.send(player, new net.minecraft.network.chat.TextComponent("§7回收站的掉落物是空的～"));
            } else {
                int pages = SherryBag.pageCount();
                int clamped = Math.max(1, Math.min(page, pages));
                container.setView(SherryBagContainer.View.BAG);
                container.setPage(clamped - 1);
            }
        }
        // 标题写死、不带页码：1.20.1 没有"改标题"的包，界面内翻页标题不会跟着变，
        // 写死页码反而误导；实时页码在第 49 格的纸张上显示。
        player.openMenu(new SimpleMenuProvider(
                (id, inv, p) -> new SherryBagMenu(id, inv, container),
                new net.minecraft.network.chat.TextComponent("回收站")));
        if (page <= 1) {
            com.qqbridge.service.Compat.send(player, new net.minecraft.network.chat.TextComponent(
                    "§7左边 §b钻石 §7= 掉落物，右边 §a刷怪蛋 §7= 生物（本轮被清的）；生物蛋点两下可以把那种生物加进白名单"));
        }
        return 1;
    }
}