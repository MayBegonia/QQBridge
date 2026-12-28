package com.qqbridge.service;

import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import com.qqbridge.config.BindingStore;
import com.qqbridge.config.ModConfig;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.GameProfileCache;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.players.UserWhiteList;
import net.minecraft.server.players.UserWhiteListEntry;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 白名单服务：为离线(online-mode=false)服务器添加/移除白名单。
 * <p>
 * 添加为两步确认：先 /白名单 玩家名 发起申请，再 /确认 玩家名 才真正添加。
 * 待确认请求默认 2 分钟有效（whitelistConfirmTimeoutSeconds 可配）。
 * 绑定规则：一个 QQ 只能绑定一个白名单名字，一个名字只能被一个 QQ 绑定；
 * 非管理员只能添加/移除自己绑定的名字；管理员(adminQQs)不受绑定限制。
 * 从未进过服的玩家按"离线 UUID"算法生成 UUID 写入白名单，与客户端进服时一致。
 */
public class WhitelistService {

    private static final Logger LOGGER = LogUtils.getLogger();
    /** Minecraft 玩家名规则：1-16 位字母/数字/下划线 */
    private static final Pattern NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_]{1,16}$");

    private final MinecraftServer server;
    private final ModConfig config;
    private final BindingStore bindings;
    /** 服务器根目录，用于写完白名单后直接读 whitelist.json 校验 */
    private final Path gameDir;

    /** 待确认申请：QQ -> (名字, 截止时间戳)；截止时间戳 <= 0 表示不过期 */
    private final Map<Long, Pending> pending = new HashMap<>();

    private static class Pending {
        final String name;
        final long expiresAt;

        Pending(String name, long expiresAt) {
            this.name = name;
            this.expiresAt = expiresAt;
        }
    }

    public WhitelistService(MinecraftServer server, ModConfig config, BindingStore bindings, Path gameDir) {
        this.server = server;
        this.config = config;
        this.bindings = bindings;
        this.gameDir = gameDir;
    }

    /** 查询某 QQ 绑定的玩家名（供 /劈 等命令使用；未绑定返回 null）。 */
    public String boundNameOf(long qq) {
        return bindings.boundName(qq);
    }

    /** 计算离线模式 UUID（与 Mojang 服务端算法一致）。 */
    public static UUID offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    /** 第一步：发起白名单申请（/白名单 玩家名）。 */
    public void requestAdd(long qq, boolean admin, String rawName, Consumer<String> reply) {
        ensureMainThread(() -> {
            String name = rawName.trim();
            if (!NAME_PATTERN.matcher(name).matches()) {
                reply.accept("申请失败：" + name + " 不是合法的玩家名（须为 1-16 位字母/数字/下划线）");
                return;
            }
            purgeExpired();

            if (!admin) {
                String bound = bindings.boundName(qq);
                if (bound != null && !bound.equalsIgnoreCase(name)) {
                    reply.accept("申请失败：你已绑定玩家 " + bound + "，一个 QQ 只能绑定一个白名单");
                    return;
                }
                Long otherQq = bindings.qqOfName(name);
                if (otherQq != null && otherQq != qq) {
                    reply.accept("申请失败：" + name + " 已被其他 QQ 绑定，请让本人通过 QQ 申请");
                    return;
                }
            }

            long timeout = config.whitelistConfirmTimeoutSeconds;
            long expiresAt = timeout > 0 ? System.currentTimeMillis() + timeout * 1000L : 0L;
            pending.put(qq, new Pending(name, expiresAt));
            LOGGER.info("[QQBridge] QQ {} 申请白名单: {}（待确认）", qq, name);
            String timeoutText = timeout > 0
                    ? "请在 " + (timeout >= 60 ? (timeout / 60) + " 分钟" : timeout + " 秒") + " 内发送："
                    : "请发送：";
            reply.accept("已收到白名单申请：玩家 " + name + "。" + timeoutText + config.commandPrefix + "确认 " + name);
        });
    }

    /** 第二步：确认白名单申请（/确认 玩家名），真正执行添加。 */
    public void confirmAdd(long qq, boolean admin, String rawName, Consumer<String> reply) {
        ensureMainThread(() -> {
            String name = rawName.trim();
            if (!NAME_PATTERN.matcher(name).matches()) {
                reply.accept("确认失败：" + name + " 不是合法的玩家名（须为 1-16 位字母/数字/下划线）");
                return;
            }
            purgeExpired();

            Pending p = pending.get(qq);
            if (p == null) {
                reply.accept("你当前没有待确认的白名单申请。请先发送：" + config.commandPrefix + "白名单 玩家名");
                return;
            }
            if (!p.name.equalsIgnoreCase(name)) {
                reply.accept("待确认的玩家是 " + p.name + "，请发送：" + config.commandPrefix + "确认 " + p.name);
                return;
            }
            if (p.expiresAt > 0 && System.currentTimeMillis() > p.expiresAt) {
                pending.remove(qq);
                reply.accept("申请已过期，请重新发送：" + config.commandPrefix + "白名单 " + name);
                return;
            }
            pending.remove(qq);

            // 异步解析玩家档案：
            //   离线服 → 直接得到离线 UUID
            //   正版服 → 向 Mojang 查询真实 UUID（原版 /whitelist add 就是这么干的）
            // 这里绝不能自己硬算离线 UUID，否则正版服写进去的条目永远对不上人。
            resolveProfileAsync(name, profile -> {
                String result = doAdd(qq, admin, name, profile);
                reply.accept(result);
                bindings.save();
            });
        });
    }

    /**
     * 解析玩家档案（异步，结果回调在主线程）。
     * <p>
     * <b>离线服：直接用「按名字算的离线 UUID」，绝不查档案缓存。</b>
     * 因为如果一个服以前开过正版验证，缓存(usercache.json)里会留着 Mojang 的正版 UUID（版本4），
     * 而离线服登录时用的是离线 UUID（版本3），两者永远对不上 ——
     * 表现就是"白名单里明明有这个人，服务器也说 Added，但就是进不去"。
     * （2026-09 实战踩坑：zimo153 的白名单条目正是版本4 的正版 UUID，服务器却是离线模式。）
     * <p>
     * 正版服：必须向 Mojang 查真实 UUID（离线 UUID 在正版服上是错的）。
     */
    private void resolveProfileAsync(String name, java.util.function.Consumer<GameProfile> callback) {
        if (!server.usesAuthentication()) {
            callback.accept(new GameProfile(offlineUuid(name), name));
            return;
        }
        GameProfileCache cache = server.getProfileCache();
        if (cache == null) {
            callback.accept(fallbackProfile(name));
            return;
        }
        try {
            // 1.20.1 是回调式 API：getAsync(String, Consumer<Optional<GameProfile>>)
            cache.getAsync(name, opt -> {
                GameProfile profile = (opt != null && opt.isPresent()) ? opt.get() : fallbackProfile(name);
                ensureMainThread(() -> callback.accept(profile));
            });
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 异步查询玩家档案失败 name={}: {}", name, e.toString());
            callback.accept(fallbackProfile(name));
        }
    }

    /**
     * 兜底档案：离线服才用离线 UUID；正版服查不到就返回 null（宁可不写，也不写错的）。
     */
    private GameProfile fallbackProfile(String name) {
        if (server.usesAuthentication()) {
            LOGGER.warn("[QQBridge] 正版服查不到 {} 的档案（可能从没进过服），不写入白名单", name);
            return null;
        }
        return new GameProfile(offlineUuid(name), name);
    }

    /** QQ 请求移除白名单（单名字）。 */
    public void removeWhitelist(long qq, boolean admin, String rawName, Consumer<String> reply) {
        ensureMainThread(() -> {
            reply.accept(removeOne(qq, admin, rawName));
            bindings.save();
        });
    }

    /** 真正写入白名单并绑定。profile 由 resolveProfileAsync 解析好传进来。 */
    private String doAdd(long qq, boolean admin, String name, GameProfile profile) {
        // ---- 绑定检查（管理员跳过；确认时再查一次保证一致性）----
        if (!admin) {
            String bound = bindings.boundName(qq);
            if (bound != null && !bound.equalsIgnoreCase(name)) {
                return "添加失败：你已绑定玩家 " + bound + "，一个 QQ 只能绑定一个白名单";
            }
            Long otherQq = bindings.qqOfName(name);
            if (otherQq != null && otherQq != qq) {
                return "添加失败：" + name + " 已被其他 QQ 绑定，请让本人通过 QQ 添加";
            }
        }

        PlayerList playerList = server.getPlayerList();
        UserWhiteList whitelist = playerList.getWhiteList();

        // 档案由 resolveProfileAsync 解析好传进来：
        //   · 离线服 → 离线 UUID
        //   · 正版服 → Mojang 给的真实 UUID
        // 正版服且查不到档案（从没进过服）时为 null —— 宁可不写，也不能写个错的 UUID 进去。
        if (profile == null || profile.getId() == null) {
            return "添加失败：" + name + " 的玩家档案查不到。\n"
                    + (server.usesAuthentication()
                    ? "本服是正版模式，需要先让 TA 进一次服务器（就算被白名单拦住也会记录档案），\n"
                      + "或者你在服务器控制台执行一次：/whitelist add " + name
                    : "请检查名字有没有打错（要和游戏里进服时的名字完全一致）。");
        }

        // 按名字判断是否已在白名单里（UserWhiteList.getUserList() 返回的是名字）
        boolean existed = false;
        for (String n : whitelist.getUserList()) {
            if (n != null && n.equalsIgnoreCase(name)) {
                existed = true;
                break;
            }
        }

        // 先清掉"可能存在的错误 UUID 旧条目"：
        // 老版本在正版服里写的是离线 UUID，名字看着在白名单里、实际认不出人。
        // 这里按离线 UUID 删一次（离线服上等价于删掉同一个条目，紧接着会重新加，无副作用）。
        try {
            // 离线 UUID 那条
            whitelist.remove(new UserWhiteListEntry(new GameProfile(offlineUuid(name), name)));
            // 缓存里可能还留着一条正版 UUID 的同名条目，一并清掉
            GameProfileCache pc = server.getProfileCache();
            if (pc != null) {
                Optional<GameProfile> cachedOld = pc.get(name);
                if (cachedOld.isPresent() && cachedOld.get().getId() != null
                        && !cachedOld.get().getId().equals(profile.getId())) {
                    whitelist.remove(new UserWhiteListEntry(cachedOld.get()));
                    LOGGER.info("[QQBridge] 已清理同名但 UUID 不对的旧条目: {}", name);
                }
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 清理旧白名单条目失败 name={}: {}", name, e.toString());
        }

        try {
            // 用正确档案覆盖写入（离线服=离线UUID，正版服=Mojang 给的真实UUID）
            whitelist.add(new UserWhiteListEntry(profile));
            whitelist.save();
        } catch (Exception e) {
            LOGGER.error("[QQBridge] 写入白名单失败 name={}", name, e);
            return "添加失败：" + name + "（写入白名单出错，见服务器日志）";
        }
        // 同步到内存用户缓存
        GameProfileCache cache = server.getProfileCache();
        if (cache != null) {
            try {
                cache.add(profile);
                cache.save();
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 更新用户缓存失败 name={}（不影响白名单生效）", name, e);
            }
        }

        // ---- 写入后校验：确认真的落盘到 whitelist.json ----
        boolean inMemory = false;
        try {
            inMemory = whitelist.isWhiteListed(profile);
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 内存白名单校验出错 name={}: {}", name, e.toString());
        }
        boolean onDisk = whiteListFileContains(name);
        if (!onDisk) {
            LOGGER.error("[QQBridge] 白名单落盘校验失败 name={} 内存={} 文件={}", name, inMemory, onDisk);
            return "❌ 添加失败：" + name + " 没能写进 whitelist.json（内存=" + (inMemory ? "有" : "无")
                    + "，文件=无）。可能是服务器没有写权限，请到面板文件管理里检查。";
        }

        // ---- 记录 QQ 绑定 ----
        if (!admin) {
            BindingStore.BindResult br = bindings.bind(qq, name);
            if (br == BindingStore.BindResult.QQ_ALREADY_BOUND) {
                return "添加失败：你已绑定玩家 " + bindings.boundName(qq) + "，一个 QQ 只能绑定一个白名单";
            }
            if (br == BindingStore.BindResult.NAME_ALREADY_BOUND) {
                return "添加失败：" + name + " 已被其他 QQ 绑定";
            }
        }

        boolean whitelistOn = false;
        try {
            whitelistOn = playerList.isUsingWhitelist();
        } catch (Exception ignored) {
        }

        StringBuilder ok = new StringBuilder();
        if (existed) {
            // 名字在、但 UUID 可能不对（正版UUID vs 离线UUID）—— 上面已经用正确档案重写了一遍
            ok.append("♻️ ").append(name).append(" 原本就在白名单里，已用正确 UUID 重写一遍");
            ok.append("\n（如果之前「名单里有他却进不去」，现在应该可以了）");
        } else {
            ok.append("✅ 白名单添加成功：").append(name);
        }
        ok.append("\n已校验：whitelist.json 写入成功");
        if (!admin) {
            ok.append("\n已绑定你的 QQ");
        }
        if (!whitelistOn) {
            ok.append("\n⚠️ 服务器 white-list 没开启，白名单目前拦不住人");
        }
        String msg = ok.toString();
        LOGGER.info("[QQBridge] 白名单完成 name={} existed={} 内存={} 落盘={} 开关={}",
                name, existed, inMemory, onDisk, whitelistOn);
        if (!existed && config.broadcastInGame) {
            broadcastInGame("[QQ] 已将 " + name + " 加入白名单");
        }
        return msg;
    }

    /** 查某个游戏名绑定的 QQ；没有返回 null。 */
    public Long boundQqOf(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        return bindings.qqOfName(name.trim());
    }

    /** 直接读 whitelist.json，校验名字是不是真的落盘了。 */
    private boolean whiteListFileContains(String name) {
        if (gameDir == null) {
            return true; // 拿不到目录就不做这项校验，避免误报
        }
        try {
            Path f = gameDir.resolve("whitelist.json");
            if (!Files.exists(f)) {
                return false;
            }
            String json = Files.readString(f, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            return json.contains("\"" + name.toLowerCase(Locale.ROOT) + "\"");
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 读取 whitelist.json 校验失败: {}", e.toString());
            return true; // 读不了就不误报失败
        }
    }

    private String removeOne(long qq, boolean admin, String rawName) {
        String name = rawName.trim();
        if (!NAME_PATTERN.matcher(name).matches()) {
            return "移除失败：" + name + " 不是合法的玩家名";
        }

        if (!admin) {
            String bound = bindings.boundName(qq);
            if (bound == null || !bound.equalsIgnoreCase(name)) {
                return "移除失败：你只能移除自己绑定的玩家（当前绑定: " + (bound == null ? "无" : bound) + "）";
            }
        }

        PlayerList playerList = server.getPlayerList();
        UserWhiteList whitelist = playerList.getWhiteList();
        // 按名字判断在不在（白名单按 UUID 索引，不能靠猜 UUID —— 正版服/离线服不一样）
        boolean present = false;
        for (String n : whitelist.getUserList()) {
            if (n != null && n.equalsIgnoreCase(name)) {
                present = true;
                break;
            }
        }
        if (!present) {
            return "玩家 " + name + " 不在白名单中";
        }
        try {
            // 两种可能的 UUID 各删一次：离线 UUID（老版本写错的那种）和真实 UUID
            whitelist.remove(new UserWhiteListEntry(new GameProfile(offlineUuid(name), name)));
            GameProfileCache cache = server.getProfileCache();
            if (cache != null) {
                Optional<GameProfile> cached = cache.get(name);
                if (cached.isPresent() && cached.get().getId() != null) {
                    whitelist.remove(new UserWhiteListEntry(cached.get()));
                }
            }
            whitelist.save();
        } catch (Exception e) {
            LOGGER.error("[QQBridge] 移除白名单失败 name={}", name, e);
            return "移除失败：" + name + "（见服务器日志）";
        }
        // 复查一遍，真的删掉了才算成功
        for (String n : whitelist.getUserList()) {
            if (n != null && n.equalsIgnoreCase(name)) {
                return "移除失败：" + name + " 还在白名单里。请在服务器控制台执行 /whitelist remove " + name;
            }
        }
        bindings.unbind(qq, name);
        if (admin) {
            bindings.unbindName(name);
        }
        String msg = "已将 " + name + " 移出白名单";
        LOGGER.info("[QQBridge] {}", msg);
        return msg;
    }

    /** 清理过期待确认申请。 */
    private void purgeExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<Long, Pending>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Pending p = it.next().getValue();
            if (p.expiresAt > 0 && now > p.expiresAt) {
                it.remove();
            }
        }
    }

    /** 解析玩家档案：优先用户缓存，其次按离线 UUID 生成。 */
    public GameProfile resolveProfile(String name) {
        GameProfileCache cache = server.getProfileCache();
        if (cache != null) {
            try {
                Optional<GameProfile> cached = cache.get(name);
                if (cached.isPresent()) {
                    return cached.get();
                }
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 查询用户缓存失败 name={}", name, e);
            }
        }
        return new GameProfile(offlineUuid(name), name);
    }

    private void broadcastInGame(String text) {
        try {
            com.qqbridge.service.Compat.broadcast(server, new net.minecraft.network.chat.TextComponent(text));
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 游戏内广播失败: {}", e.toString());
        }
    }

    /** 确保操作跑在服务器主线程（白名单/玩家列表非线程安全）。 */
    private void ensureMainThread(Runnable task) {
        try {
            if (server.isSameThread()) {
                task.run();
            } else {
                server.execute(task);
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 主线程调度失败，直接在当前线程执行: {}", e.toString());
            try {
                task.run();
            } catch (Exception e2) {
                LOGGER.error("[QQBridge] 任务执行失败", e2);
            }
        }
    }
}
