package com.qqbridge.service;

import com.mojang.brigadier.context.CommandContext;
import com.qqbridge.QQBridgeMod;
import com.qqbridge.config.ModConfig;
import com.qqbridge.onebot.OneBotClient;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * 通用游戏内指令（v1.4.0）：
 * <pre>
 *   /suicide   自杀（只能杀自己，所有人都有权限，无需 OP）
 *              中文别名：/自杀；另有 /killme
 *   /qqbridge  诊断：显示 mod 版本 + OneBot 地址 + QQ 连接状态（v1.4.6）
 *              中文别名：/机器人状态
 * </pre>
 */
@Mod.EventBusSubscriber(modid = QQBridgeMod.MOD_ID)
public class UtilityCommands {

    /** 同一玩家的自杀冷却（毫秒），防止手滑连点造成反复死亡 */
    private static final long COOLDOWN_MS = 3000L;
    private static final java.util.Map<java.util.UUID, Long> LAST_USE = new java.util.HashMap<>();

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        var d = event.getDispatcher();
        // 不设置 requires → 所有人（含非 OP）都能使用
        d.register(Commands.literal("suicide").executes(UtilityCommands::suicide));
        d.register(Commands.literal("自杀").executes(UtilityCommands::suicide));
        d.register(Commands.literal("killme").executes(UtilityCommands::suicide));
        d.register(Commands.literal("qqbridge").executes(UtilityCommands::status));
        // 异常移动记录（仅 OP）
        d.register(Commands.literal("移动记录")
                .requires(s -> s.hasPermission(2))
                .executes(ctx -> movements(ctx, 10))
                .then(Commands.argument("条数", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 50))
                        .executes(ctx -> movements(ctx,
                                com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "条数")))));
        d.register(Commands.literal("movements")
                .requires(s -> s.hasPermission(2))
                .executes(ctx -> movements(ctx, 10))
                .then(Commands.argument("条数", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 50))
                        .executes(ctx -> movements(ctx,
                                com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "条数")))));
        d.register(Commands.literal("机器人状态").executes(UtilityCommands::status));
        // 真隐身（仅 OP）：连装备和手持都看不见，TAB 也查不到
        d.register(Commands.literal("隐身")
                .requires(s -> s.hasPermission(2))
                .executes(UtilityCommands::vanish));
        d.register(Commands.literal("vanish")
                .requires(s -> s.hasPermission(2))
                .executes(UtilityCommands::vanish));
        d.register(Commands.literal("现身")
                .requires(s -> s.hasPermission(2))
                .executes(UtilityCommands::vanish));
        d.register(Commands.literal("unvanish")
                .requires(s -> s.hasPermission(2))
                .executes(UtilityCommands::vanish));
    }

    /** /隐身 或 /现身 —— 一个指令来回切。 */
    private static int vanish(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getEntity() instanceof ServerPlayer sp ? sp : null;
        if (player == null) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent("该指令只能由游戏内玩家使用。"));
            return 0;
        }
        boolean nowVanished = VanishService.toggle(player);
        if (nowVanished) {
            com.qqbridge.service.Compat.send(player, new net.minecraft.network.chat.TextComponent(
                    "§b[隐身] §a已隐身。别人看不到你（装备、手持、名字牌都没有），TAB 列表里也没有你。\n"
                            + "§7再输一次 §f/隐身 §7解除。"));
        } else {
            com.qqbridge.service.Compat.send(player, new net.minecraft.network.chat.TextComponent(
                    "§b[隐身] §e已解除隐身。\n"
                            + "§7如果别人还是看不到你，重新进一次服务器即可（进服会重发所有数据）。"));
        }
        return 1;
    }

    private static int suicide(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getEntity() instanceof ServerPlayer sp ? sp : null;
        if (player == null) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent("该指令只能由游戏内玩家使用。"));
            return 0;
        }
        if (player.isDeadOrDying()) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent("你已经死了，别鞭尸了。"));
            return 0;
        }
        long now = System.currentTimeMillis();
        Long last = LAST_USE.get(player.getUUID());
        if (last != null && now - last < COOLDOWN_MS) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent("别急，喘口气再死（3 秒冷却）。"));
            return 0;
        }
        LAST_USE.put(player.getUUID(), now);
        com.qqbridge.service.Compat.send(player, new net.minecraft.network.chat.TextComponent("§7你结束了自己的一生……"));
        player.kill();
        return 1;
    }

    /** /qqbridge —— 一眼看清"mod 到底加载了没、QQ 到底能不能用"。 */
    private static int status(CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack src = ctx.getSource();
        final QQBridgeMod mod = QQBridgeMod.instance();
        final StringBuilder sb = new StringBuilder();
        sb.append("§b===== QQBridge 诊断 =====\n");
        sb.append("§7Mod 版本: §a").append(QQBridgeMod.modVersion()).append("\n");
        if (mod == null) {
            sb.append("§cmod 实例未就绪（加载可能失败）");
            src.sendSuccess(new net.minecraft.network.chat.TextComponent(sb.toString()), false);
            return 0;
        }
        final ModConfig cfg = mod.config();
        final OneBotClient client = mod.client();
        final boolean op = src.hasPermission(2);
        if (cfg == null) {
            sb.append("§c配置尚未加载（服务器可能还没启动完成）\n");
        } else {
            sb.append("§7OneBot 地址: §f").append(op ? cfg.wsUrl : "（仅 OP 可见）").append("\n");
            sb.append("§7连接令牌: §f").append(cfg.accessToken != null && !cfg.accessToken.isBlank()
                    ? "已配置" : "§c未配置").append("\n");
            sb.append("§7证书文件: §f").append(cfg.tlsCaFile == null || cfg.tlsCaFile.isBlank()
                    ? "§c未配置" : cfg.tlsCaFile).append("\n");
        }
        if (client == null) {
            sb.append("§cWebSocket: 客户端未创建");
            src.sendSuccess(new net.minecraft.network.chat.TextComponent(sb.toString()), false);
            return 0;
        }
        sb.append("§7WebSocket: ").append(client.isConnected() ? "§a已连接 ✅" : "§c未连接 ❌")
          .append("\n§7正在主动探测 NapCat 与 QQ 账号状态……");

        // 网络调用不能在服务器线程上做：先回一条，探测完再回第二条
        src.sendSuccess(new net.minecraft.network.chat.TextComponent(sb.toString()), false);
        final MinecraftServer server = src.getServer();
        mod.probeNapCatAsync(6000L).thenAccept(probe -> {
            final String report = probe.chatReport();
            if (server != null) {
                server.execute(() -> src.sendSuccess(new net.minecraft.network.chat.TextComponent("§b===== 探测结果 =====\n" + report), false));
            }
        });
        return 1;
    }

    /** /移动记录 [条数]：查看最近的异常移动记录（仅 OP）。 */
    private static int movements(CommandContext<CommandSourceStack> ctx, int count) {
        String text = com.qqbridge.service.MovementWatch.formatRecent(count);
        for (String line : text.split("\n")) {
            ctx.getSource().sendSuccess(new net.minecraft.network.chat.TextComponent(line), false);
        }
        return 1;
    }
}
