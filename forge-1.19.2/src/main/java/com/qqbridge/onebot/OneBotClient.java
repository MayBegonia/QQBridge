package com.qqbridge.onebot;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import com.qqbridge.bot.CommandHandler;
import com.qqbridge.config.ModConfig;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OneBot v11 (NapCat) 正向 WebSocket 客户端。
 * 使用 JDK 自带 java.net.http，无需额外依赖；断线自动重连（指数退避）。
 */
public class OneBotClient {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new Gson();

    /** 从 JSON 里安全取一个 long（字段不存在 / 不是数字都返回 0）。 */
    private static long asLong(JsonObject obj, String key) {
        try {
            if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()) {
                return obj.get(key).getAsLong();
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }

    private final ModConfig config;
    private final CommandHandler handler;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private volatile WebSocket socket;
    /** 当前这次连接的“结束信号”：onClose/onError 时完成，runLoop 靠它阻塞等待。 */
    private volatile CompletableFuture<Void> sessionEnd = new CompletableFuture<>();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "qqbridge-net");
        t.setDaemon(true);
        return t;
    });
    private HttpClient http;
    private Thread connectThread;

    /** 串行发送线程：保证消息按配置间隔发出，避免突发被风控 */
    private final java.util.concurrent.ScheduledExecutorService sender =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "qqbridge-sender");
                t.setDaemon(true);
                return t;
            });
    private final java.util.concurrent.atomic.AtomicLong nextSendAt =
            new java.util.concurrent.atomic.AtomicLong(0L);

    /** 按 sendMinIntervalMs 平滑发送；0 = 立即发。 */
    private void paced(Runnable task) {
        int interval = config != null ? config.sendMinIntervalMs : 0;
        if (interval <= 0) {
            task.run();
            return;
        }
        long now = System.currentTimeMillis();
        long slot = nextSendAt.updateAndGet(prev -> Math.max(now, prev) + interval) - interval;
        long delay = Math.max(0L, slot - now);
        try {
            sender.schedule(task, delay, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            task.run();
        }
    }

    /** 主动调用的等待表：echo → future（用于 /qqbridge 的端到端探测）。 */
    private final Map<String, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final AtomicLong echoSeq = new AtomicLong();

    /** 当前实际连通的地址（ws/wss 自动回退后会更新） */
    private volatile String activeUrl;

    /** 把 ws:// 换成 wss://，反之亦然；其他协议返回 null */
    private static String alternateScheme(String url) {
        if (url == null) {
            return null;
        }
        if (url.startsWith("wss://")) {
            return "ws://" + url.substring(6);
        }
        if (url.startsWith("ws://")) {
            return "wss://" + url.substring(5);
        }
        return null;
    }

    public OneBotClient(ModConfig config, CommandHandler handler) {
        this.config = config;
        this.handler = handler;
    }

    /** 启动连接线程（可重入安全）。 */
    public synchronized void start() {
        if (running.get()) {
            return;
        }
        running.set(true);
        HttpClient.Builder httpBuilder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1)
                .executor(executor);
        // wss:// 自签证书支持（可选）：配置了 tlsCaFile 或 tlsInsecureSkipVerify 时生效
        javax.net.ssl.SSLContext tlsCtx = TlsSupport.build(config);
        if (tlsCtx != null) {
            httpBuilder.sslContext(tlsCtx);
            javax.net.ssl.SSLParameters tlsParams = TlsSupport.parameters(config);
            if (tlsParams != null) {
                httpBuilder.sslParameters(tlsParams);
            }
        }
        http = httpBuilder.build();
        connectThread = new Thread(this::runLoop, "qqbridge-connect");
        connectThread.setDaemon(true);
        connectThread.start();
        LOGGER.info("[QQBridge] 开始连接 QQ (OneBot WS): {}", config.wsUrl);
    }

    public synchronized void shutdown() {
        running.set(false);
        WebSocket ws = socket;
        socket = null;
        connected.set(false);
        sessionEnd.complete(null); // 唤醒可能正在等待的连接线程
        failPending(new IllegalStateException("Mod 正在关闭"));
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "server stopping");
            } catch (Exception ignored) {
            }
        }
        executor.shutdownNow();
        try {
            sender.shutdownNow();
        } catch (Throwable ignored) {
        }
    }

    /** 机器人自己的 QQ（从收到的消息里记录）。 */
    private volatile long selfId;

    public long selfId() {
        return selfId;
    }

    public void setSelfId(long id) {
        if (id > 0) {
            this.selfId = id;
        }
    }

    public boolean isConnected() {
        return connected.get();
    }

    private void runLoop() {
        int attempt = 0;
        long baseDelay = config.reconnectDelayMinSec;
        long maxDelay = config.reconnectDelayMaxSec;
        while (running.get()) {
            long startedAt = System.currentTimeMillis();
            try {
                attempt++;
                LOGGER.info("[QQBridge] 连接尝试 #{} -> {}", attempt, config.wsUrl);
                connectOnce(); // 阻塞直到这次连接真正断开（onClose / onError）
                LOGGER.warn("[QQBridge] 与 QQ 的连接已断开");
            } catch (Exception e) {
                LOGGER.warn("[QQBridge] 连接 QQ 失败: {}", e.toString());
            }
            if (!running.get()) break;
            // 只要稳定连接超过 30 秒，就认为上次成功，重连退避重新从最小延迟开始
            if (System.currentTimeMillis() - startedAt >= 30_000L) {
                attempt = 0;
            }
            // 指数退避
            long delay = Math.min(baseDelay * (1L << Math.min(Math.max(attempt, 1) - 1, 4)), maxDelay);
            LOGGER.info("[QQBridge] {} 秒后重连……", delay);
            try {
                Thread.sleep(delay * 1000L);
            } catch (InterruptedException ie) {
                break;
            }
        }
        LOGGER.info("[QQBridge] 连接线程退出");
    }

    private void connectOnce() throws Exception {
        CompletableFuture<Void> closed = new CompletableFuture<>();
        WebSocket.Listener listener = new Listener(closed);

        String primary = activeUrl != null ? activeUrl : config.wsUrl;
        String alternate = alternateScheme(primary);
        WebSocket ws = null;
        Throwable lastError = null;

        for (String candidate : new String[]{primary, alternate}) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            java.net.http.WebSocket.Builder builder = http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(15));
            // OneBot/NapCat 访问令牌（可选）：配置了才带 Authorization 头
            if (config.accessToken != null && !config.accessToken.isBlank()) {
                builder.header("Authorization", "Bearer " + config.accessToken.trim());
            }
            try {
                ws = builder.buildAsync(URI.create(candidate), listener).get(20, TimeUnit.SECONDS);
                if (!candidate.equals(primary)) {
                    LOGGER.warn("[QQBridge] 主地址 {} 连不上，已自动改用 {}", primary, candidate);
                }
                activeUrl = candidate;
                break;
            } catch (Exception e) {
                Throwable cause = (e instanceof ExecutionException && e.getCause() != null) ? e.getCause() : e;
                lastError = cause;
                LOGGER.warn("[QQBridge] 连接 {} 失败: {}", candidate, cause.toString());
            }
        }
        if (ws == null) {
            throw new IllegalStateException("ws/wss 都连不上: " + lastError, lastError);
        }
        this.socket = ws;
        this.sessionEnd = closed;
        // 关键：在这里阻塞，直到 onClose / onError 通知连接结束。
        // （以前这里直接返回，导致刚连上就被判定“已断开”并进入 60 秒重连循环）
        try {
            closed.get();
        } catch (ExecutionException | java.util.concurrent.CancellationException ignored) {
            // onError 已经打过日志了，这里不再重复
        }
        this.socket = null;
    }

    private class Listener implements WebSocket.Listener {
        private final StringBuilder partial = new StringBuilder();
        private final CompletableFuture<Void> closed;

        Listener(CompletableFuture<Void> closed) {
            this.closed = closed;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            LOGGER.info("[QQBridge] QQ 连接已建立 (OneBot WS 在线)");
            connected.set(true);
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            webSocket.request(1);
            if (last) {
                String text = partial.toString();
                partial.setLength(0);
                dispatch(text);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            LOGGER.warn("[QQBridge] QQ 连接关闭 (code={}, reason={})", statusCode, reason);
            connected.set(false);
            socket = null;
            failPending(new IllegalStateException("QQ 连接已关闭 (code=" + statusCode + ")"));
            closed.complete(null);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            LOGGER.warn("[QQBridge] QQ 连接异常: {}", error.toString());
            connected.set(false);
            socket = null;
            failPending(error);
            closed.complete(null);
        }
    }

    private void dispatch(String raw) {
        try {
            JsonObject root = GSON.fromJson(raw, JsonObject.class);
            if (root == null) return;
            // 主动调用（带 echo）的回复：交给等待者，不作为消息处理
            if (root.has("echo") && root.get("echo").isJsonPrimitive()) {
                String echo = root.get("echo").getAsString();
                CompletableFuture<JsonObject> waiter = echo != null ? pending.remove(echo) : null;
                if (waiter != null) {
                    waiter.complete(root);
                    return;
                }
            }
            String postType = root.has("post_type") && root.get("post_type").isJsonPrimitive()
                    ? root.get("post_type").getAsString() : "";
            if ("meta_event".equals(postType)) {
                // 心跳等元事件：忽略
                return;
            }
            if ("notice".equals(postType)) {
                // 通知事件：目前只关心"有人进群"（group_increase）
                String noticeType = root.has("notice_type") && root.get("notice_type").isJsonPrimitive()
                        ? root.get("notice_type").getAsString() : "";
                if ("group_increase".equals(noticeType)) {
                    long groupId = asLong(root, "group_id");
                    long userId = asLong(root, "user_id");
                    if (groupId != 0L && userId != 0L) {
                        try {
                            handler.handleGroupIncrease(groupId, userId);
                        } catch (Exception e) {
                            LOGGER.warn("[QQBridge] 处理进群事件失败: {}", e.toString());
                        }
                    }
                }
                return;
            }
            QMessage msg = QMessage.fromJson(root);
            if (msg != null) {
                handler.handle(msg);
            }
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 解析 OneBot 消息失败: {}", e.toString());
        }
    }

    /**
     * 主动调用一个 OneBot API 并等待回复（带超时）。
     * <p>
     * 用于 /qqbridge 的端到端健康检查：能拿到回复 = NapCat 活着；
     * 再看回复里的 online / retcode 就能判断"QQ 账号本身在不在线"。
     */
    public CompletableFuture<JsonObject> call(String action, JsonObject params, long timeoutMs) {
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        WebSocket ws = socket;
        if (ws == null || !connected.get()) {
            future.completeExceptionally(new IllegalStateException("Mod 未连接 NapCat"));
            return future;
        }
        String echo = "qqbridge-" + echoSeq.incrementAndGet();
        JsonObject root = new JsonObject();
        root.addProperty("action", action);
        root.addProperty("echo", echo);
        if (params != null) {
            root.add("params", params);
        }
        pending.put(echo, future);
        try {
            ws.sendText(root.toString(), true);
        } catch (Exception e) {
            pending.remove(echo);
            future.completeExceptionally(e);
            return future;
        }
        CompletableFuture.delayedExecutor(timeoutMs, TimeUnit.MILLISECONDS).execute(() -> {
            CompletableFuture<JsonObject> f = pending.remove(echo);
            if (f != null) {
                f.completeExceptionally(new TimeoutException("NapCat 在 " + timeoutMs + "ms 内没有回复 " + action));
            }
        });
        return future;
    }

    /** 群成员显示名缓存：group:user → 名字 */
    private final Map<String, String> nameCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** 整群成员列表上次拉取时间 */
    private final Map<String, Long> groupListAt = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 取群成员显示名：群名片 > 群昵称 > QQ 号。
     * 有缓存（10 分钟），失败一律回退 QQ 号，绝不让调用方等太久。
     */
    public String groupMemberName(long groupId, long userId) {
        String key = groupId + ":" + userId;
        String cached = nameCache.get(key);
        if (cached != null) {
            return cached;
        }
        String fallback = String.valueOf(userId);

        // 1) 单个查询
        try {
            JsonObject params = new JsonObject();
            params.addProperty("group_id", groupId);
            params.addProperty("user_id", userId);
            JsonObject resp = call("get_group_member_info", params, 2500).get(3000, TimeUnit.MILLISECONDS);
            String name = extractName(resp);
            if (name != null) {
                nameCache.put(key, name);
                return name;
            }
        } catch (Throwable ignored) {
        }

        // 2) 整群列表拉一次（缓存 10 分钟），成员多时也能一次全拿到
        String groupKey = "list:" + groupId;
        Long stamp = groupListAt.get(groupKey);
        long now = System.currentTimeMillis();
        if (stamp == null || now - stamp > 10L * 60L * 1000L) {
            try {
                JsonObject params = new JsonObject();
                params.addProperty("group_id", groupId);
                JsonObject resp = call("get_group_member_list", params, 5000).get(6000, TimeUnit.MILLISECONDS);
                if (resp != null && resp.has("data") && resp.get("data").isJsonArray()) {
                    for (com.google.gson.JsonElement el : resp.getAsJsonArray("data")) {
                        if (!el.isJsonObject()) {
                            continue;
                        }
                        JsonObject m = el.getAsJsonObject();
                        if (!m.has("user_id")) {
                            continue;
                        }
                        long uid = m.get("user_id").getAsLong();
                        String card = m.has("card") && !m.get("card").isJsonNull() ? m.get("card").getAsString() : "";
                        String nick = m.has("nickname") && !m.get("nickname").isJsonNull() ? m.get("nickname").getAsString() : "";
                        String n = (card != null && !card.isBlank()) ? card : nick;
                        if (n != null && !n.isBlank()) {
                            nameCache.put(groupId + ":" + uid, n);
                        }
                    }
                    groupListAt.put(groupKey, now);
                }
            } catch (Throwable ignored) {
            }
        }
        String fromList = nameCache.get(key);
        if (fromList != null) {
            return fromList;
        }
        // 失败结果也缓存 60 秒，避免刷接口
        nameCache.put(key, fallback);
        return fallback;
    }

    private static String extractName(JsonObject resp) {
        if (resp == null || !resp.has("data") || !resp.get("data").isJsonObject()) {
            return null;
        }
        JsonObject data = resp.getAsJsonObject("data");
        String card = data.has("card") && !data.get("card").isJsonNull() ? data.get("card").getAsString() : "";
        String nick = data.has("nickname") && !data.get("nickname").isJsonNull() ? data.get("nickname").getAsString() : "";
        String name = (card != null && !card.isBlank()) ? card : nick;
        return (name != null && !name.isBlank()) ? name : null;
    }

    /** 连接断开时，让所有等待中的调用立刻失败，避免一直挂着。 */
    private void failPending(Throwable cause) {
        for (Map.Entry<String, CompletableFuture<JsonObject>> e : pending.entrySet()) {
            CompletableFuture<JsonObject> f = pending.remove(e.getKey());
            if (f != null) {
                f.completeExceptionally(cause);
            }
        }
    }

    /** 发送群消息。 */
    public void sendGroupMessage(long groupId, String message) {
        JsonObject root = new JsonObject();
        root.addProperty("action", "send_group_msg");
        JsonObject params = new JsonObject();
        params.addProperty("group_id", groupId);
        params.addProperty("message", message);
        root.add("params", params);
        final String json = root.toString();
        paced(() -> send(json));
    }

    /** 发送私聊消息。 */
    public void sendPrivateMessage(long userId, String message) {
        JsonObject root = new JsonObject();
        root.addProperty("action", "send_private_msg");
        JsonObject params = new JsonObject();
        params.addProperty("user_id", userId);
        params.addProperty("message", message);
        root.add("params", params);
        final String json = root.toString();
        paced(() -> send(json));
    }

    /** 群内 @ 某人并附带文本（消息段数组形式）。 */
    public void sendGroupAtMessage(long groupId, long userId, String text) {
        JsonObject root = new JsonObject();
        root.addProperty("action", "send_group_msg");
        JsonObject params = new JsonObject();
        params.addProperty("group_id", groupId);
        com.google.gson.JsonArray msg = new com.google.gson.JsonArray();

        JsonObject at = new JsonObject();
        at.addProperty("type", "at");
        JsonObject atData = new JsonObject();
        atData.addProperty("qq", userId);
        at.add("data", atData);
        msg.add(at);

        if (text != null && !text.isEmpty()) {
            JsonObject seg = new JsonObject();
            seg.addProperty("type", "text");
            JsonObject segData = new JsonObject();
            segData.addProperty("text", text);
            seg.add("data", segData);
            msg.add(seg);
        }
        params.add("message", msg);
        root.add("params", params);
        final String json = root.toString();
        paced(() -> send(json));
    }

    /** 一条消息里 @ 多个人，每人一段文本（用于合并多条回执）。 */
    public void sendGroupAtMessageMulti(long groupId, java.util.List<Long> qqs, java.util.List<String> texts) {
        if (qqs == null || qqs.isEmpty()) {
            return;
        }
        JsonObject root = new JsonObject();
        root.addProperty("action", "send_group_msg");
        JsonObject params = new JsonObject();
        params.addProperty("group_id", groupId);
        com.google.gson.JsonArray msg = new com.google.gson.JsonArray();
        for (int i = 0; i < qqs.size(); i++) {
            if (i > 0) {
                JsonObject nl = new JsonObject();
                nl.addProperty("type", "text");
                JsonObject nlData = new JsonObject();
                nlData.addProperty("text", "\n");
                nl.add("data", nlData);
                msg.add(nl);
            }
            JsonObject at = new JsonObject();
            at.addProperty("type", "at");
            JsonObject atData = new JsonObject();
            atData.addProperty("qq", qqs.get(i));
            at.add("data", atData);
            msg.add(at);

            String text = (texts != null && i < texts.size()) ? texts.get(i) : "";
            if (text != null && !text.isEmpty()) {
                JsonObject seg = new JsonObject();
                seg.addProperty("type", "text");
                JsonObject segData = new JsonObject();
                segData.addProperty("text", " " + text);
                seg.add("data", segData);
                msg.add(seg);
            }
        }
        params.add("message", msg);
        root.add("params", params);
        final String json = root.toString();
        paced(() -> send(json));
    }

    /** 群禁言。durationSeconds &lt;= 0 表示解除禁言。 */
    public void setGroupBan(long groupId, long userId, int durationSeconds) {
        JsonObject root = new JsonObject();
        root.addProperty("action", "set_group_ban");
        JsonObject params = new JsonObject();
        params.addProperty("group_id", groupId);
        params.addProperty("user_id", userId);
        if (durationSeconds > 0) {
            params.addProperty("duration", durationSeconds);
        }
        root.add("params", params);
        send(root.toString());
    }

    private void send(String json) {
        WebSocket ws = socket;
        if (ws == null || !connected.get()) {
            LOGGER.warn("[QQBridge] QQ 未连接，消息丢弃: {}", json);
            return;
        }
        try {
            ws.sendText(json, true);
        } catch (Exception e) {
            LOGGER.warn("[QQBridge] 发送 QQ 消息失败: {}", e.toString());
        }
    }
}
