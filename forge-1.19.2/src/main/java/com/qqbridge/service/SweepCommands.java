package com.qqbridge.service;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.qqbridge.QQBridgeMod;
import com.qqbridge.config.ModConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.List;

/**
 * 手动清理（扫地）指令，和回收站界面完全分开：
 * <pre>
 *   /扫地               仅 OP：立刻清理掉落物 + 敌对生物（两套计时器都归零）
 *                       别名：/sweep、/清理、/清怪
 *   /扫地 掉落物        仅 OP：只清掉落物
 *   /扫地 生物          仅 OP：只清敌对生物
 *   /扫地 列表          仅 OP：列出当前加载的敌对生物、哪些会被清、哪些被保护
 *   /扫地 白名单移除 ID 仅 OP：把某个实体从生物白名单里删掉
 * </pre>
 */
@Mod.EventBusSubscriber(modid = QQBridgeMod.MOD_ID)
public class SweepCommands {

    /** 手动清理的指令名（主名 + 英文/中文别名） */
    private static final String[] SWEEP_NAMES = {"扫地", "sweep", "清理", "清怪"};

    @SubscribeEvent
    public static void onRegister(RegisterCommandsEvent event) {
        var d = event.getDispatcher();
        // 手动清理：仅 OP（权限等级 2，和 UtilityCommands 的隐身指令一个写法）
        for (String name : SWEEP_NAMES) {
            d.register(Commands.literal(name)
                    .requires(src -> src.hasPermission(2))
                    .executes(SweepCommands::sweepAll)
                    .then(Commands.literal("掉落物")
                            .executes(ctx -> sweepKind(ctx, SweepService.Kind.ITEM)))
                    .then(Commands.literal("物品")
                            .executes(ctx -> sweepKind(ctx, SweepService.Kind.ITEM)))
                    .then(Commands.literal("生物")
                            .executes(ctx -> sweepKind(ctx, SweepService.Kind.MOB)))
                    .then(Commands.literal("怪物")
                            .executes(ctx -> sweepKind(ctx, SweepService.Kind.MOB)))
                    .then(Commands.literal("列表")
                            .executes(SweepCommands::listMobs))
                    .then(Commands.literal("白名单移除")
                            .then(Commands.argument("实体ID", StringArgumentType.string())
                                    .executes(SweepCommands::removeWhitelist))));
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
     */
    private static int sweepAll(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        ModConfig cfg = config();
        if (cfg != null && !cfg.sweepEnabled) {
            src.sendFailure(Component.literal("§c垃圾桶（自动清理）当前是关闭的（sweepEnabled=false），已忽略"));
            return 0;
        }
        SweepService.sweepNow(src.getServer());
        src.sendSuccess(Component.literal("§a垃圾桶开工了（手动清理：掉落物 + 敌对生物），自动清理已重新计时"), false);
        return 1;
    }

    /** {@code /扫地 掉落物} 或 {@code /扫地 生物} —— 只清其中一类。 */
    private static int sweepKind(CommandContext<CommandSourceStack> ctx, SweepService.Kind kind) {
        CommandSourceStack src = ctx.getSource();
        ModConfig cfg = config();
        if (cfg != null && !cfg.sweepEnabled) {
            src.sendFailure(Component.literal("§c垃圾桶（自动清理）当前是关闭的（sweepEnabled=false），已忽略"));
            return 0;
        }
        if (kind == SweepService.Kind.MOB && cfg != null
                && (cfg.sweepMobIntervalMinutes == null || cfg.sweepMobIntervalMinutes <= 0)) {
            src.sendFailure(Component.literal("§c配置里敌对生物清理已关闭（sweepMobIntervalMinutes <= 0），已忽略"));
            return 0;
        }
        SweepService.sweepNow(src.getServer(), kind);
        src.sendSuccess(Component.literal("§a已手动清理" + kind.label + "，对应自动清理已重新计时"), false);
        return 1;
    }

    /** {@code /扫地 白名单移除 <实体ID>} —— 从生物白名单里删掉一个（仅 OP）。 */
    private static int removeWhitelist(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        String id = StringArgumentType.getString(ctx, "实体ID").trim();
        boolean removed = SweepMobWhitelist.remove(id);
        if (removed) {
            src.sendSuccess(Component.literal("§a已从生物白名单移除 §f" + id + " §7（以后会重新被清理）"), true);
            return 1;
        }
        src.sendFailure(Component.literal("§c白名单里没有 §f" + id));
        return 0;
    }

    /** {@code /扫地 列表} —— 列出当前加载的敌对生物，标出哪些会被清、哪些被保护。 */
    private static int listMobs(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        MinecraftServer srv = src.getServer();
        List<String> lines = SweepService.listHostileEntities(srv);
        for (String line : lines) {
            src.sendSuccess(Component.literal(line), false);
        }
        return lines.size();
    }
}
