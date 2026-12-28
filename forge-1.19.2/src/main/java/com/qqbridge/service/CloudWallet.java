package com.qqbridge.service;

import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import com.qqbridge.config.PlayerWallet;
import com.qqbridge.onebot.OneBotClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.slf4j.Logger;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 钱包云同步：把"余额非 0 的玩家"作为快照，通过 NapCat <b>私聊发给自己</b>，
 * 服务器启动时再读回。
 * <p>
 * 快照格式（每 2500 字符一条，必要时分片）：
 * <pre>
 * 【钱包v1】#1/2 共57人 总额18340
 * 123456789,500
 * 987654321,20
 * </pre>
 * 头部的"共N人 / 总额"用于校验：数量或总额对不上 → 判定这份不完整，丢弃。
 * <p>
 * 只有余额变化（且防抖时间到）才写一次，避免刷屏和被 QQ 风控。
 */
public final class CloudWallet {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String MARK = "【钱包v1】";
    private static final int MAX_CHARS = 2500;

    private final PlayerWallet wallet;
    private final Supplier<ModConfig> cfgSupplier;
    private final Supplier<OneBotClient> clientSupplier;

    private volatile boolean dirty;
    private volatile boolean loadTried;
    private long lastSaveAt;
    private long lastAttemptLog;

    public CloudWallet(PlayerWallet wallet, Supplier<ModConfig> cfg, Supplier<OneBotClient> client) {
        this.wallet = wallet;
        this.cfgSupplier = cfg;
        this.clientSupplier = client;
        wallet.onChanged = this::markDirty;
    }

    public void markDirty() {
        dirty = true;
    }

    /** 每秒调用一次。 */
    public void tick(long now) {
        ModConfig cfg = cfgSupplier.get();
        if (cfg == null || !cfg.walletCloudEnabled) {
            return;
        }
        if (!loadTried) {
            loadTried = true;
            loadAsync();
        }
        if (dirty && now - lastSaveAt >= Math.max(5, cfg.walletCloudDebounceSeconds) * 1000L) {
            dirty = false;
            lastSaveAt = now;
            saveAsync();
        }
    }

    /** 关服时强制存一次。 */
    public void flushNow() {
        if (!dirty) {
            return;
        }
        dirty = false;
        lastSaveAt = System.currentTimeMillis();
        saveAsync();
    }

    private long target(OneBotClient client, ModConfig cfg) {
        if (cfg.walletCloudTarget > 0) {
            return cfg.walletCloudTarget;
        }
        long self = client.selfId();
        return self > 0 ? self : 0;
    }

    private void saveAsync() {
        OneBotClient client = clientSupplier.get();
        ModConfig cfg = cfgSupplier.get();
        if (client == null || cfg == null || !client.isConnected()) {
            dirty = true;
            return;
        }
        long to = target(client, cfg);
        if (to <= 0) {
            long now = System.currentTimeMillis();
            if (now - lastAttemptLog > 60_000L) {
                lastAttemptLog = now;
                LOGGER.warn("[QQBridge] 钱包云同步：还拿不到机器人自身 QQ，跳过本次（可配置 walletCloudTarget）");
            }
            dirty = true;
            return;
        }
        List<String> chunks = buildChunks(wallet.snapshotNonZero());
        try {
            for (String chunk : chunks) {
                client.sendPrivateMessage(to, chunk);
            }
            LOGGER.info("[QQBridge] 钱包已同步到云端（{} 片，{} 名有币玩家）", chunks.size(),
                    wallet.snapshotNonZero().size());
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 钱包云同步失败: {}", e.toString());
            dirty = true;
        }
    }

    /** 生成快照分片（第一片带"共N人 总额"，每片带 #i/n）。 */
    private List<String> buildChunks(Map<Long, Integer> snap) {
        List<String> lines = new ArrayList<>();
        for (Map.Entry<Long, Integer> e : snap.entrySet()) {
            lines.add(e.getKey() + "," + e.getValue());
        }
        int total = wallet.totalCoins();
        // 先按字符数切片
        List<List<String>> groups = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        int curLen = 0;
        for (String line : lines) {
            if (curLen + line.length() + 1 > MAX_CHARS - 80 && !cur.isEmpty()) {
                groups.add(cur);
                cur = new ArrayList<>();
                curLen = 0;
            }
            cur.add(line);
            curLen += line.length() + 1;
        }
        groups.add(cur);

        List<String> out = new ArrayList<>();
        int n = groups.size();
        for (int i = 0; i < n; i++) {
            StringBuilder sb = new StringBuilder();
            sb.append(MARK).append('#').append(i + 1).append('/').append(n);
            if (i == 0) {
                sb.append(" 共").append(snap.size()).append("人 总额").append(total)
                        .append(" t=").append(System.currentTimeMillis());
            }
            sb.append('\n');
            for (String line : groups.get(i)) {
                sb.append(line).append('\n');
            }
            out.add(sb.toString().trim());
        }
        return out;
    }

    /** 启动时从 QQ 私聊历史里找最新一份完整快照。 */
    private void loadAsync() {
        OneBotClient client = clientSupplier.get();
        ModConfig cfg = cfgSupplier.get();
        if (client == null || cfg == null) {
            return;
        }
        long to = target(client, cfg);
        if (to <= 0) {
            return;
        }
        JsonObject params = new JsonObject();
        params.addProperty("user_id", to);
        params.addProperty("count", 30);
        client.call("get_friend_msg_history", params, 8000L).whenComplete((resp, err) -> {
            try {
                if (err != null || resp == null) {
                    LOGGER.warn("[QQBridge] 读取钱包历史失败: {}", err == null ? "null" : err.toString());
                    return;
                }
                JsonObject data = resp.has("data") && resp.get("data").isJsonObject()
                        ? resp.getAsJsonObject("data") : resp;
                JsonArray messages = data.has("messages") && data.get("messages").isJsonArray()
                        ? data.getAsJsonArray("messages") : null;
                if (messages == null) {
                    return;
                }
                applyFromHistory(messages);
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 解析钱包历史异常: {}", e.toString());
            }
        });
    }

    private void applyFromHistory(JsonArray messages) {
        // 最新的消息在前；从新往旧收集，直到遇到 #1/n
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            String t = extractText(messages.get(i));
            if (t != null) {
                texts.add(t);
            }
        }
        List<String> picked = new ArrayList<>();
        boolean gotFirst = false;
        for (String t : texts) {
            String head = t.trim();
            if (!head.startsWith(MARK)) {
                continue;
            }
            picked.add(t);
            if (head.contains("#1/")) {
                gotFirst = true;
                break;
            }
        }
        if (!gotFirst || picked.isEmpty()) {
            LOGGER.info("[QQBridge] 云端没有可用的钱包快照，使用本地文件");
            return;
        }
        // picked 是倒序（n..1），反转成 1..n
        java.util.Collections.reverse(picked);
        Map<Long, Integer> map = new HashMap<>();
        int declaredCount = -1;
        int declaredTotal = -1;
        long declaredTime = -1L;
        for (String chunk : picked) {
            String[] rows = chunk.split("\n");
            for (String row : rows) {
                String line = row.trim();
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith(MARK)) {
                    declaredCount = parseIntBetween(line, "共", "人");
                    declaredTotal = parseIntBetween(line, "总额", null);
                    int ti = line.indexOf("t=");
                    if (ti >= 0) {
                        try {
                            declaredTime = Long.parseLong(line.substring(ti + 2).trim().split("\\s+")[0]);
                        } catch (Exception ignored) {
                        }
                    }
                    continue;
                }
                int comma = line.indexOf(',');
                if (comma <= 0) {
                    continue;
                }
                try {
                    long qq = Long.parseLong(line.substring(0, comma).trim());
                    int coins = Integer.parseInt(line.substring(comma + 1).trim());
                    map.put(qq, coins);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (map.isEmpty()) {
            return;
        }
        int sum = 0;
        for (int v : map.values()) {
            sum += v;
        }
        if (declaredCount >= 0 && map.size() != declaredCount) {
            LOGGER.warn("[QQBridge] 钱包快照不完整（人数 {} != {}），已忽略", map.size(), declaredCount);
            return;
        }
        if (declaredTotal >= 0 && sum != declaredTotal) {
            LOGGER.warn("[QQBridge] 钱包快照总额不符（{} != {}），已忽略", sum, declaredTotal);
            return;
        }
        long cloudTime = declaredTime;
        long localTime = 0L;
        try {
            if (wallet.file() != null && Files.exists(wallet.file())) {
                localTime = Files.getLastModifiedTime(wallet.file()).toMillis();
            }
        } catch (Exception ignored) {
        }
        if (localTime >= cloudTime && cloudTime > 0) {
            LOGGER.info("[QQBridge] 本地钱包比云端新（本地 {} >= 云端 {}），保留本地并准备上传", localTime, cloudTime);
            markDirty();
            return;
        }
        wallet.replaceAll(map);
        LOGGER.info("[QQBridge] 已从云端恢复钱包：{} 名有币玩家，总额 {}", map.size(), sum);
    }

    private static int parseIntBetween(String s, String from, String to) {
        int i = s.indexOf(from);
        if (i < 0) {
            return -1;
        }
        i += from.length();
        int j = to == null ? s.length() : s.indexOf(to, i);
        if (j < 0) {
            j = s.length();
        }
        StringBuilder sb = new StringBuilder();
        for (int k = i; k < j; k++) {
            char c = s.charAt(k);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            } else if (sb.length() > 0) {
                break;
            }
        }
        try {
            return sb.length() == 0 ? -1 : Integer.parseInt(sb.toString());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 从 OneBot 消息对象里抽纯文本。 */
    private static String extractText(JsonElement msgEl) {
        try {
            if (!msgEl.isJsonObject()) {
                return null;
            }
            JsonObject m = msgEl.getAsJsonObject();
            if (m.has("message") && m.get("message").isJsonArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonElement seg : m.getAsJsonArray("message")) {
                    if (!seg.isJsonObject()) {
                        continue;
                    }
                    JsonObject s = seg.getAsJsonObject();
                    if (s.has("type") && "text".equals(s.get("type").getAsString())) {
                        JsonObject d = s.getAsJsonObject("data");
                        if (d != null && d.has("text")) {
                            sb.append(d.get("text").getAsString());
                        }
                    }
                }
                return sb.toString();
            }
            if (m.has("raw_message")) {
                return m.get("raw_message").getAsString();
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
