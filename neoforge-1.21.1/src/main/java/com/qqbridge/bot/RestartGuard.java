package com.qqbridge.bot;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 重启命令防滥用守卫。
 * 规则：同一 QQ 在窗口期（默认 3600 秒 = 1 小时）内第 N 次（默认 2 次）请求重启时返回 WARN（@ 警告一次，本次仍执行），
 * 警告后继续请求（窗口内第 N+1 次起）返回 MUTE（由调用方禁言 1 小时并拒绝执行）。
 */
public class RestartGuard {

    public enum Action {
        /** 放行，无警告 */
        PROCEED,
        /** 达到告警阈值：应 @ 警告一次，本次仍可执行 */
        WARN,
        /** 已被警告后仍继续：应禁言并拒绝本次重启 */
        MUTE
    }

    private final long windowMs;
    private final int warnAt;

    private final Map<Long, Deque<Long>> stamps = new HashMap<>();
    private final Map<Long, Boolean> warned = new HashMap<>();

    public RestartGuard(int windowSeconds, int warnAt) {
        this.windowMs = windowSeconds * 1000L;
        this.warnAt = Math.max(2, warnAt);
    }

    /** 记录一次请求并给出裁决。 */
    public synchronized Action check(long userId) {
        long now = System.currentTimeMillis();
        Deque<Long> q = stamps.computeIfAbsent(userId, k -> new ArrayDeque<>());
        // 清掉超出窗口的旧记录
        Iterator<Long> it = q.iterator();
        boolean any = false;
        while (it.hasNext()) {
            long t = it.next();
            if (now - t > windowMs) {
                it.remove();
            } else {
                any = true;
            }
        }
        q.addLast(now);
        int count = q.size();

        boolean wasWarned = warned.getOrDefault(userId, false);
        if (count >= warnAt + 1) {
            warned.put(userId, true);
            return Action.MUTE;
        }
        if (count >= warnAt) {
            if (!wasWarned) {
                warned.put(userId, true);
                return Action.WARN;
            }
            // 已警告过且又达到阈值（窗口滑动导致计数回到阈值）——按重复滥用处理
            return Action.MUTE;
        }
        if (!any) {
            warned.remove(userId);
        }
        return Action.PROCEED;
    }
}
