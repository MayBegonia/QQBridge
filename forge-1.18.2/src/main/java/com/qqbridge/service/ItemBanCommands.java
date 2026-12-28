package com.qqbridge.service;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.qqbridge.QQBridgeMod;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * 游戏内物品封禁指令（v1.4.2，需要 OP / 权限等级 2）。
 * 原版物品与模组物品都支持，四种写法（都有 Tab 补全）：
 * <pre>
 *   /itemban tnt                    原版物品（自动补 minecraft:）
 *   /itemban cogwheel               只写物品名：全模组唯一时自动识别
 *   /itemban create cogwheel        命名空间 + 物品名（模组物品推荐）
 *   /itemban "create:cogwheel"      带引号的完整 ID（冒号必须写在引号里）
 *   /itemban remove &lt;同上&gt;         解禁
 *   /itemban list                   查看名单
 * 中文别名：/封禁物品、/解禁物品；其他别名：/banitem、/unbanitem
 * </pre>
 * 因为本 Mod 只装服务端，指令参数只能用原版参数类型（原版参数不允许冒号），
 * 所以完整 ID 需要加引号，或用"命名空间 物品名"两段式。
 */
@Mod.EventBusSubscriber(modid = QQBridgeMod.MOD_ID)
public class ItemBanCommands {

    /** 所有模组命名空间（minecraft、create 等） */
    private static final SuggestionProvider<CommandSourceStack> NAMESPACE_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(namespaces(), builder);

    /** 指定命名空间下的物品名 */
    private static final SuggestionProvider<CommandSourceStack> NAMESPACE_PATH_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(pathsOf(readNamespace(ctx)), builder);

    /** 任意命名空间的物品名（跨模组，按已输入内容自动过滤） */
    private static final SuggestionProvider<CommandSourceStack> ANY_PATH_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(ItemBanService.allPathsSorted(), builder);

    /** 带引号的完整 ID（例："create:cogwheel"） */
    private static final SuggestionProvider<CommandSourceStack> FULL_ID_SUGGESTIONS = (ctx, builder) -> {
        List<String> quoted = new ArrayList<>();
        for (String id : ItemBanService.allIdsSorted()) {
            quoted.add("\"" + id + "\"");
        }
        return SharedSuggestionProvider.suggest(quoted, builder);
    };

    private static TreeSet<String> namespaces() {
        TreeSet<String> out = new TreeSet<>();
        for (String id : ItemBanService.allIdsSorted()) {
            int i = id.indexOf(':');
            if (i > 0) {
                out.add(id.substring(0, i));
            }
        }
        return out;
    }

    private static TreeSet<String> pathsOf(String namespace) {
        TreeSet<String> out = new TreeSet<>();
        String prefix = namespace + ":";
        for (String id : ItemBanService.allIdsSorted()) {
            if (id.startsWith(prefix)) {
                out.add(id.substring(prefix.length()));
            }
        }
        return out;
    }

    private static String readNamespace(CommandContext<CommandSourceStack> ctx) {
        try {
            return StringArgumentType.getString(ctx, "namespace");
        } catch (IllegalArgumentException e) {
            return "minecraft";
        }
    }

    /** 组合出完整物品 ID：优先带引号的完整 ID，否则"命名空间 + 物品名"或单个物品名。 */
    private static String itemIdOf(CommandContext<CommandSourceStack> ctx) {
        try {
            return StringArgumentType.getString(ctx, "fullid");
        } catch (IllegalArgumentException ignored) {
            // 不是引号写法，继续
        }
        String path = StringArgumentType.getString(ctx, "item");
        return readNamespace(ctx) + ":" + path;
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> d = event.getDispatcher();
        registerAll(d, "itemban");
        registerAll(d, "banitem");
        registerAll(d, "封禁物品");
        registerRemoveOnly(d, "unbanitem");
        registerRemoveOnly(d, "解禁物品");
    }

    private static void registerAll(CommandDispatcher<CommandSourceStack> d, String name) {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(name)
                .requires(src -> src.hasPermission(2));
        withItemArgs(root, ItemBanCommands::add);
        LiteralArgumentBuilder<CommandSourceStack> add = Commands.literal("add");
        withItemArgs(add, ItemBanCommands::add);
        LiteralArgumentBuilder<CommandSourceStack> addCn = Commands.literal("添加");
        withItemArgs(addCn, ItemBanCommands::add);
        LiteralArgumentBuilder<CommandSourceStack> remove = Commands.literal("remove");
        withItemArgs(remove, ItemBanCommands::remove);
        LiteralArgumentBuilder<CommandSourceStack> removeCn = Commands.literal("解除");
        withItemArgs(removeCn, ItemBanCommands::remove);
        root.then(add).then(addCn).then(remove).then(removeCn);
        root.then(Commands.literal("list").executes(ItemBanCommands::list));
        root.then(Commands.literal("列表").executes(ItemBanCommands::list));
        d.register(root);
    }

    private static void registerRemoveOnly(CommandDispatcher<CommandSourceStack> d, String name) {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(name)
                .requires(src -> src.hasPermission(2));
        withItemArgs(root, ItemBanCommands::remove);
        d.register(root);
    }

    /**
     * 给命令节点挂上三种物品参数写法（互为兄弟节点，Brigadier 会依次尝试）：
     * ・item                         物品名（跨模组补全，唯一时自动识别）
     * ・namespace + item             命名空间 + 物品名（模组物品）
     * ・fullid                       带引号的完整 ID
     */
    private static void withItemArgs(LiteralArgumentBuilder<CommandSourceStack> parent,
                                     Command<CommandSourceStack> action) {
        parent.then(Commands.argument("item", StringArgumentType.word())
                .suggests(ANY_PATH_SUGGESTIONS)
                .executes(action));
        parent.then(Commands.argument("namespace", StringArgumentType.word())
                .suggests(NAMESPACE_SUGGESTIONS)
                .then(Commands.argument("item", StringArgumentType.word())
                        .suggests(NAMESPACE_PATH_SUGGESTIONS)
                        .executes(action)));
        parent.then(Commands.argument("fullid", StringArgumentType.string())
                .suggests(FULL_ID_SUGGESTIONS)
                .executes(action));
    }

    private static int add(CommandContext<CommandSourceStack> ctx) {
        ItemBanService svc = ItemBanService.get();
        if (svc == null || !svc.isEnabled()) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent("物品封禁未启用（config/qqbridge.json 里 itemBanEnabled 设为 true）。"));
            return 0;
        }
        String raw = itemIdOf(ctx);
        String err = svc.add(raw);
        if (err != null) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent(err));
            return 0;
        }
        String id = ItemBanService.resolve(raw).isOk() ? ItemBanService.resolve(raw).id : ItemBanService.normalize(raw);
        ctx.getSource().sendSuccess(new net.minecraft.network.chat.TextComponent(
                "已封禁物品 " + id + "（禁止合成/拾取/使用/放置，背包中出现会被自动清除）"), true);
        return 1;
    }

    private static int remove(CommandContext<CommandSourceStack> ctx) {
        ItemBanService svc = ItemBanService.get();
        if (svc == null || !svc.isEnabled()) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent("物品封禁未启用。"));
            return 0;
        }
        String raw = itemIdOf(ctx);
        String err = svc.remove(raw);
        if (err != null) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent(err));
            return 0;
        }
        String id = ItemBanService.resolve(raw).isOk() ? ItemBanService.resolve(raw).id : ItemBanService.normalize(raw);
        ctx.getSource().sendSuccess(new net.minecraft.network.chat.TextComponent("已解禁物品 " + id), true);
        return 1;
    }

    private static int list(CommandContext<CommandSourceStack> ctx) {
        ItemBanService svc = ItemBanService.get();
        if (svc == null || !svc.isEnabled()) {
            ctx.getSource().sendFailure(new net.minecraft.network.chat.TextComponent("物品封禁未启用。"));
            return 0;
        }
        var items = svc.list();
        if (items.isEmpty()) {
            ctx.getSource().sendSuccess(new net.minecraft.network.chat.TextComponent("当前封禁名单为空。"), false);
            return 1;
        }
        StringBuilder sb = new StringBuilder("已封禁 " + items.size() + " 个物品：");
        int shown = 0;
        for (String s : items) {
            if (shown >= 40) {
                sb.append(" …等").append(items.size()).append("个");
                break;
            }
            sb.append(shown == 0 ? " " : ", ").append(s);
            shown++;
        }
        String text = sb.toString();
        ctx.getSource().sendSuccess(new net.minecraft.network.chat.TextComponent(text), false);
        return 1;
    }
}
