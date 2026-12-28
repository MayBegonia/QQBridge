package com.qqbridge.onebot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;

/**
 * 归一化后的 QQ 消息（OneBot v11 事件 → 简单结构）。
 */
public class QMessage {

    public static final int TYPE_GROUP = 1;
    public static final int TYPE_PRIVATE = 2;

    public final int type;
    public final long groupId;
    public final long userId;
    /** 机器人自己的 QQ 号（OneBot 事件的 self_id），用于判断"有没有 @ 机器人" */
    public final long selfId;
    /** 纯文本内容（@ 等非文本段会以 [at] 占位） */
    public final String text;
    /** 消息中被 @ 的 QQ 列表（对应 @ 消息段 data.qq） */
    public final List<Long> atQqs;

    public QMessage(int type, long groupId, long userId, long selfId, String text, List<Long> atQqs) {
        this.type = type;
        this.groupId = groupId;
        this.userId = userId;
        this.selfId = selfId;
        this.text = text;
        this.atQqs = atQqs == null ? new ArrayList<>() : atQqs;
    }

    public boolean isGroup() {
        return type == TYPE_GROUP;
    }

    public boolean isPrivate() {
        return type == TYPE_PRIVATE;
    }

    /** 这条消息有没有 @ 机器人本人。 */
    public boolean isAtSelf() {
        return selfId != 0L && atQqs.contains(selfId);
    }

    /** 第一个被 @ 的 QQ；未 @ 返回 0。 */
    public long firstAt() {
        return atQqs.isEmpty() ? 0L : atQqs.get(0);
    }

    /** 尝试从 OneBot 事件 JSON 解析出一条消息；非消息事件返回 null。 */
    public static QMessage fromJson(JsonObject root) {
        String postType = str(root.get("post_type"));
        if (!"message".equals(postType)) {
            return null;
        }
        String messageType = str(root.get("message_type"));
        long groupId = lng(root.get("group_id"));
        long userId = lng(root.get("user_id"));
        long selfId = lng(root.get("self_id"));
        List<Long> atQqs = new ArrayList<>();
        String text = extractText(root.get("message"), atQqs);
        if (text == null) {
            text = "";
        }
        if ("group".equals(messageType)) {
            return new QMessage(TYPE_GROUP, groupId, userId, selfId, text, atQqs);
        }
        if ("private".equals(messageType)) {
            return new QMessage(TYPE_PRIVATE, groupId, userId, selfId, text, atQqs);
        }
        return null;
    }

    /** 把 OneBot 的 message 字段（数组或字符串）抽成纯文本，同时收集 @ 对象。 */
    private static String extractText(JsonElement message, List<Long> atQqs) {
        if (message == null) {
            return "";
        }
        if (message.isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            JsonArray arr = message.getAsJsonArray();
            for (JsonElement el : arr) {
                if (el == null || !el.isJsonObject()) continue;
                JsonObject seg = el.getAsJsonObject();
                String segType = str(seg.get("type"));
                JsonObject data = seg.has("data") && seg.get("data").isJsonObject()
                        ? seg.getAsJsonObject("data") : new JsonObject();
                if ("at".equals(segType)) {
                    long atQq = lng(data.get("qq"));
                    if (atQq != 0L && !atQqs.contains(atQq)) {
                        atQqs.add(atQq);
                    }
                    if (sb.length() > 0) sb.append(' ');
                    sb.append("[at]");
                } else if ("text".equals(segType)) {
                    String t = str(data.get("text"));
                    if (!t.isEmpty()) {
                        if (sb.length() > 0) sb.append(' ');
                        sb.append(t);
                    }
                } else {
                    // 图片等其他段占位
                    if (sb.length() > 0) sb.append(' ');
                    sb.append('[').append(segType).append(']');
                }
            }
            return sb.toString().trim();
        }
        if (message.isJsonPrimitive()) {
            String raw = message.getAsString();
            // 去掉 CQ 码，如 [CQ:at,qq=123] [CQ:image,file=xxx]
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[CQ:at,qq=(\\d+)\\]").matcher(raw);
            while (m.find()) {
                long atQq = Long.parseLong(m.group(1));
                if (!atQqs.contains(atQq)) {
                    atQqs.add(atQq);
                }
            }
            return raw.replaceAll("\\[CQ:[^\\]]*\\]", "").trim();
        }
        return "";
    }

    private static String str(JsonElement e) {
        if (e == null || !(e instanceof JsonPrimitive)) return "";
        JsonPrimitive p = (JsonPrimitive) e;
        return p.isString() ? p.getAsString() : p.toString();
    }

    private static long lng(JsonElement e) {
        if (e == null || !(e instanceof JsonPrimitive)) return 0L;
        try {
            return ((JsonPrimitive) e).getAsLong();
        } catch (Exception ex) {
            return 0L;
        }
    }
}
