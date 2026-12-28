package com.qqbridge.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.logging.LogUtils;
import com.qqbridge.QQBridgeMod;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * 物品封禁（v2.0.1）：完全禁用——禁止合成、拾取、使用、放置，
 * 背包/护甲/副手里出现即自动清除并提示。
 * 名单持久化 config/qqbridge-banneditems.json。
 * <p>
 * 物品 ID 支持三种写法：
 * ・tnt                     原版物品（自动补 minecraft:）
 * ・create:cogwheel         完整 ID（QQ 命令用；游戏内需加引号 "create:cogwheel"）
 * ・create cogwheel         命名空间 + 物品名（游戏内两段式，支持 Tab 补全）
 * ・cogwheel                只写物品名：全模组唯一时自动识别
 */
public class ItemBanService {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static volatile ItemBanService INSTANCE;

    private final Path file;
    private final boolean enabled;
    private final Set<String> ids = new LinkedHashSet<>();

    public ItemBanService(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled;
    }

    public static ItemBanService get() {
        return INSTANCE;
    }

    public static void setInstance(ItemBanService service) {
        INSTANCE = service;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 解析结果。 */
    public static class Resolution {
        public final String id;
        public final String error;
        public final List<String> candidates;

        Resolution(String id, String error, List<String> candidates) {
            this.id = id;
            this.error = error;
            this.candidates = candidates;
        }

        public boolean isOk() {
            return id != null;
        }
    }

    /** 读取名单。 */
    public synchronized void load() {
        ids.clear();
        if (file == null || !Files.exists(file)) {
            return;
        }
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            List<String> list = GSON.fromJson(r, new TypeToken<List<String>>() {
            }.getType());
            if (list != null) {
                for (String s : list) {
                    String norm = normalize(s);
                    if (norm != null) {
                        ids.add(norm);
                    }
                }
            }
            LOGGER.info("[QQBridge] 已加载 {} 个被封禁物品", ids.size());
        } catch (Exception e) {
            LOGGER.error("[QQBridge] 读取物品封禁名单失败: {}", file, e);
        }
    }

    public synchronized void save() {
        try {
            QQBridgeMod.ensureParentDir(file);
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(new ArrayList<>(ids), w);
            }
        } catch (IOException e) {
            LOGGER.warn("[QQBridge] 写入物品封禁名单失败: {}", file, e.toString());
        }
    }

    /** 规范化物品 ID：补全 minecraft: 前缀并转小写。非法返回 null。 */
    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return null;
        }
        if (!s.contains(":")) {
            s = "minecraft:" + s;
        }
        ResourceLocation rl = ResourceLocation.tryParse(s);
        if (rl == null) {
            return null;
        }
        return rl.toString();
    }

    /** 物品 ID 是否存在（原版 + 所有已装模组）。 */
    public static boolean itemExists(String normalizedId) {
        ResourceLocation rl = ResourceLocation.tryParse(normalizedId);
        return rl != null && BuiltInRegistries.ITEM.containsKey(rl);
    }

    /** 当前注册表里的物品总数（原版 + 模组），用于启动日志自检。 */
    public static int registrySize() {
        try {
            return BuiltInRegistries.ITEM.keySet().size();
        } catch (Exception e) {
            return -1;
        }
    }

    /** 按物品名（不含命名空间）在全注册表中查找，返回所有匹配的完整 ID。 */
    public static List<String> findByPath(String path) {
        List<String> out = new ArrayList<>();
        String p = path == null ? "" : path.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty()) {
            return out;
        }
        for (ResourceLocation rl : BuiltInRegistries.ITEM.keySet()) {
            if (rl.getPath().equals(p)) {
                out.add(rl.toString());
            }
        }
        out.sort(String::compareTo);
        return out;
    }

    /**
     * 解析用户输入为可用的物品 ID（尽量宽容）。
     * 依次尝试：完整/简写 ID → 按物品名全表唯一匹配 → 报错（多个候选时给出列表）。
     */
    public static Resolution resolve(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            return new Resolution(null, "物品ID不能为空", null);
        }
        String norm = normalize(trimmed);
        if (norm != null && itemExists(norm)) {
            return new Resolution(norm, null, null);
        }
        String path = trimmed.toLowerCase(Locale.ROOT);
        int colon = path.indexOf(':');
        if (colon >= 0) {
            path = path.substring(colon + 1);
        }
        List<String> matches = findByPath(path);
        if (matches.size() == 1) {
            return new Resolution(matches.get(0), null, null);
        }
        if (matches.size() > 1) {
            return new Resolution(null,
                    "有多个已装模组都提供名为 " + path + " 的物品，请写明命名空间：", matches);
        }
        return new Resolution(null,
                "找不到物品 " + (norm != null ? norm : trimmed) + "（原版与已装模组里都没有这个 ID）", null);
    }

    /** 添加封禁，返回 null 表示成功，否则返回错误说明。 */
    public synchronized String add(String raw) {
        Resolution r = resolve(raw);
        if (!r.isOk()) {
            return formatError(r);
        }
        if (ids.contains(r.id)) {
            return "物品 " + r.id + " 已在封禁名单中";
        }
        ids.add(r.id);
        save();
        return null;
    }

    /** 解除封禁，返回 null 表示成功。 */
    public synchronized String remove(String raw) {
        Resolution r = resolve(raw);
        if (!r.isOk()) {
            // 解禁时若物品已卸载（模组被移除），也允许直接按规范化 ID 从名单移除
            String norm = normalize(raw);
            if (norm != null && ids.remove(norm)) {
                save();
                return null;
            }
            return formatError(r);
        }
        if (!ids.remove(r.id)) {
            return "物品 " + r.id + " 不在封禁名单中";
        }
        save();
        return null;
    }

    private static String formatError(Resolution r) {
        StringBuilder sb = new StringBuilder(r.error);
        if (r.candidates != null && !r.candidates.isEmpty()) {
            sb.append('\n');
            int shown = 0;
            for (String c : r.candidates) {
                if (shown >= 8) {
                    sb.append("……");
                    break;
                }
                sb.append(shown == 0 ? "  " : "、").append(c);
                shown++;
            }
        }
        return sb.toString();
    }

    public synchronized List<String> list() {
        return new ArrayList<>(ids);
    }

    /** 该物品是否被封禁。 */
    public boolean isBanned(ItemStack stack) {
        if (!enabled || stack == null || stack.isEmpty()) {
            return false;
        }
        if (ids.isEmpty()) {
            return false;
        }
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return key != null && ids.contains(key.toString());
    }

    /** 物品显示名（用于提示）。 */
    public static String idOf(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return "unknown";
        }
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return key == null ? "unknown" : key.toString();
    }

    /** 用于 Tab 补全：全部物品 ID（含模组物品）。 */
    public static Set<String> allIdsSorted() {
        return new TreeSet<>(BuiltInRegistries.ITEM.keySet().stream().map(ResourceLocation::toString).toList());
    }

    /** 用于 Tab 补全：全部物品名（去重，不含命名空间），跨模组。 */
    public static Set<String> allPathsSorted() {
        TreeSet<String> out = new TreeSet<>();
        for (ResourceLocation rl : BuiltInRegistries.ITEM.keySet()) {
            out.add(rl.getPath());
        }
        return out;
    }
}
