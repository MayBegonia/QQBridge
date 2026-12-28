package com.qqbridge.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.logging.LogUtils;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 生物白名单 —— 玩家在「生物」页面里点怪物蛋加进来的、<b>以后不再被清理</b>的生物种类。
 * <p>
 * 和 {@link ModConfig#sweepKeepEntities} 的区别：
 * <ul>
 *   <li>{@code sweepKeepEntities} 是<b>配置里手写</b>的（运维用），这里的是<b>玩家在界面上点</b>的；</li>
 *   <li>这里有<b>谁加的 + 什么时候</b>，界面里能显示，方便追责/回溯；</li>
 *   <li>落盘到 {@code config/qqbridge-sweepmobs.json}，重启不丢。</li>
 * </ul>
 * 判定时两者<b>取并集</b>（{@link SweepService#shouldKeepMob} 两个都会看）。
 * <p>
 * 原版生物（命名空间 {@code minecraft}）默认<b>不让普通玩家加</b>，只有 OP 能加
 * （防止有人把僵尸/骷髅加白变成无限刷怪场）。
 */
public final class SweepMobWhitelist {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Type LIST_TYPE = new TypeToken<List<Entry>>() {
    }.getType();

    /** 时间戳的显示格式（服务器本地时区，例如 {@code 07-28 21:03}） */
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** 实体 ID（小写全名）→ 记录（保持添加顺序） */
    private static final Map<String, Entry> ENTRIES = new LinkedHashMap<>();

    /** 落盘路径（服务器启动时由 {@link #load(Path)} 设定） */
    private static Path file;

    private SweepMobWhitelist() {
    }

    /** 落盘文件路径（getter，供日志/提示用）。 */
    public static Path file() {
        return file;
    }

    /**
     * 从磁盘读白名单（服务器启动时调一次）。文件不存在 = 空白名单，不报错。
     */
    public static synchronized void load(Path path) {
        file = path;
        ENTRIES.clear();
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            List<Entry> parsed = GSON.fromJson(r, LIST_TYPE);
            if (parsed != null) {
                for (Entry e : parsed) {
                    if (e == null || e.entity == null || e.entity.isBlank()) {
                        continue;
                    }
                    e.entity = e.entity.trim().toLowerCase(Locale.ROOT);
                    if (e.by == null) {
                        e.by = "?";
                    }
                    ENTRIES.put(e.entity, e);
                }
            }
            LOGGER.info("[QQBridge] 生物白名单已加载：{} 个（{}）", ENTRIES.size(), path);
        } catch (Exception e) {
            LOGGER.error("[QQBridge] 生物白名单解析失败，按空白名单处理：{}", e.toString());
        }
    }

    /** 把当前白名单写回磁盘（添加/移除后调）。 */
    public static synchronized void save() {
        if (file == null) {
            return;
        }
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(new ArrayList<>(ENTRIES.values()), LIST_TYPE, w);
            }
        } catch (IOException e) {
            LOGGER.warn("[QQBridge] 生物白名单保存失败：{}", e.toString());
        }
    }

    /**
     * 加一个生物种类到白名单。
     *
     * @param entityId 完整实体 ID，如 {@code cataclysm:ignis}
     * @param playerName 谁加的（显示用）
     * @return true = 新加的；false = 本来就在名单里
     */
    public static synchronized boolean add(String entityId, String playerName) {
        if (entityId == null || entityId.isBlank()) {
            return false;
        }
        String id = entityId.trim().toLowerCase(Locale.ROOT);
        if (ENTRIES.containsKey(id)) {
            return false;
        }
        Entry e = new Entry();
        e.entity = id;
        e.by = playerName == null || playerName.isBlank() ? "?" : playerName;
        e.time = System.currentTimeMillis();
        ENTRIES.put(id, e);
        save();
        LOGGER.info("[QQBridge] {} 把 {} 加入了生物白名单", e.by, id);
        return true;
    }

    /** 移除（运维/调试用；界面暂不提供）。 */
    public static synchronized boolean remove(String entityId) {
        if (entityId == null) {
            return false;
        }
        boolean removed = ENTRIES.remove(entityId.trim().toLowerCase(Locale.ROOT)) != null;
        if (removed) {
            save();
        }
        return removed;
    }

    /** 这个实体 ID 在白名单里吗。 */
    public static synchronized boolean contains(String entityId) {
        return entityId != null && ENTRIES.containsKey(entityId.trim().toLowerCase(Locale.ROOT));
    }

    /** 某个实体（实例）的种类在白名单里吗。 */
    public static boolean contains(Entity entity) {
        if (entity == null) {
            return false;
        }
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        return key != null && contains(key.toString());
    }

    /** 名单条数。 */
    public static synchronized int size() {
        return ENTRIES.size();
    }

    /** 总页数（至少 1）。 */
    public static synchronized int pageCount() {
        int pages = (size() + SherryBag.SLOTS_PER_PAGE - 1) / SherryBag.SLOTS_PER_PAGE;
        return Math.max(1, pages);
    }

    /** 夹页码。 */
    public static synchronized int clampPage(int page) {
        return Math.max(0, Math.min(page, pageCount() - 1));
    }

    /** 按添加顺序取第 index 条；越界返回 null。 */
    public static synchronized Entry get(int index) {
        if (index < 0 || index >= ENTRIES.size()) {
            return null;
        }
        int i = 0;
        for (Entry e : ENTRIES.values()) {
            if (i == index) {
                return e;
            }
            i++;
        }
        return null;
    }

    /** 是否原版生物（命名空间 minecraft）。 */
    public static boolean isVanilla(String entityId) {
        if (entityId == null) {
            return false;
        }
        int idx = entityId.indexOf(':');
        String ns = idx < 0 ? entityId : entityId.substring(0, idx);
        return "minecraft".equalsIgnoreCase(ns);
    }

    /** 白名单里的一条：哪个生物、谁加的、什么时候。 */
    public static final class Entry {

        /** 完整实体 ID（小写） */
        private String entity;
        /** 添加者玩家名 */
        private String by;
        /** 添加时间（毫秒） */
        private long time;

        /** 实体 ID。 */
        public String entity() {
            return entity;
        }

        /** 谁加的。 */
        public String by() {
            return by == null ? "?" : by;
        }

        /** 时间戳（毫秒）。 */
        public long time() {
            return time;
        }

        /** 时间的可读写法，例如 {@code 07-28 21:03}。 */
        public String timeText() {
            return TIME_FORMAT.format(Instant.ofEpochMilli(time));
        }
    }
}
