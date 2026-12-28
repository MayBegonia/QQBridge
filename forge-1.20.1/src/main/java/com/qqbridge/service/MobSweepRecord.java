package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 本轮清理掉的敌对生物名录（只记"种类 + 数量"，不存实体本身）。
 * <p>
 * 用途：{@code /回收站} → 「生物」页面里用"怪物蛋"把上一轮清掉的生物种类列出来，
 * 让玩家自己点蛋决定"以后别清这个"（加进 {@link SweepMobWhitelist}）。
 * <p>
 * 和 {@link SherryBag} 一样<b>只保留到下一轮</b>：每轮生物清理开始前先清空。
 * 所以玩家看到的是"刚刚被清的"，错过就要等下一轮刷新。
 */
public final class MobSweepRecord {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 每页显示多少种（和箱子前 5 行一致） */
    public static final int SLOTS_PER_PAGE = 45;

    /** 一次清理里的一种生物 */
    public static final class Hit {
        private final String id;
        private final boolean vanilla;
        private int count;

        Hit(String id, boolean vanilla, int count) {
            this.id = id;
            this.vanilla = vanilla;
            this.count = count;
        }

        /** 完整实体 ID，如 {@code cataclysm:ignis} */
        public String id() {
            return id;
        }

        /** 是不是原版生物（命名空间 = minecraft） */
        public boolean vanilla() {
            return vanilla;
        }

        /** 这一轮清掉了几只 */
        public int count() {
            return count;
        }
    }

    /** 实体 ID → 命中记录（保持插入顺序，界面里顺序稳定一点） */
    private static final Map<String, Hit> HITS = new LinkedHashMap<>();

    private MobSweepRecord() {
    }

    /** 记录一次清理（每种生物记一只，count 累加）。 */
    public static synchronized void record(Entity entity, int amount) {
        if (entity == null) {
            return;
        }
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        if (key == null) {
            return;
        }
        String id = key.toString();
        boolean vanilla = "minecraft".equalsIgnoreCase(key.getNamespace());
        Hit hit = HITS.get(id);
        if (hit == null) {
            HITS.put(id, new Hit(id, vanilla, amount));
        } else {
            hit.count += amount;
        }
    }

    /** 直接按实体类型记（生成预览时用不到，留着给测试/指令）。 */
    public static synchronized void record(EntityType<?> type, int amount) {
        if (type == null) {
            return;
        }
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(type);
        if (key == null) {
            return;
        }
        String id = key.toString();
        boolean vanilla = "minecraft".equalsIgnoreCase(key.getNamespace());
        Hit hit = HITS.get(id);
        if (hit == null) {
            HITS.put(id, new Hit(id, vanilla, amount));
        } else {
            hit.count += amount;
        }
    }

    /** 每轮开清之前先清空。 */
    public static synchronized void clear() {
        HITS.clear();
    }

    /** 当前记录到的种类数。 */
    public static synchronized int size() {
        return HITS.size();
    }

    /** 总页数（至少 1，方便界面显示 1/1）。 */
    public static synchronized int pageCount() {
        int pages = (size() + SLOTS_PER_PAGE - 1) / SLOTS_PER_PAGE;
        return Math.max(1, pages);
    }

    /** 夹一下页码，防止界面停在已经不存在的页上。 */
    public static synchronized int clampPage(int page) {
        return Math.max(0, Math.min(page, pageCount() - 1));
    }

    /** 显示顺序（插入顺序）里第 index 个命中记录；越界返回 null。 */
    public static synchronized Hit get(int index) {
        if (index < 0 || index >= HITS.size()) {
            return null;
        }
        int i = 0;
        for (Hit hit : HITS.values()) {
            if (i == index) {
                return hit;
            }
            i++;
        }
        return null;
    }

    /** 按实体 ID 查这一轮清了几只（0 = 这轮没清到）。 */
    public static synchronized int countOf(String entityId) {
        if (entityId == null) {
            return 0;
        }
        Hit hit = HITS.get(entityId);
        return hit == null ? 0 : hit.count;
    }

    /** 全部命中（只读快照，给日志/诊断用）。 */
    public static synchronized List<Hit> snapshot() {
        return new ArrayList<>(HITS.values());
    }

    /** 日志友好的一行描述。 */
    public static synchronized String describe() {
        if (HITS.isEmpty()) {
            return "（无）";
        }
        StringBuilder sb = new StringBuilder();
        for (Hit hit : HITS.values()) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append(hit.id).append('×').append(hit.count);
        }
        return sb.toString();
    }

    /** 版本迁移/调试时方便看：把当前内容打到日志。 */
    public static synchronized void logTo(Logger logger) {
        if (HITS.isEmpty()) {
            (logger == null ? LOGGER : logger).info("[QQBridge] 本轮被清的敌对生物：无");
        } else {
            (logger == null ? LOGGER : logger).info("[QQBridge] 本轮被清的敌对生物：{}", describe());
        }
    }

    /** 小写化工具（保护名单比较用）。 */
    static String lower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
