package com.qqbridge.service;

/**
 * 服务器主线程心跳。
 * <p>
 * 每个 tick 在主线程上打一次时间戳；QQ 命令线程读到"很久没 tick"就说明
 * 主线程卡死（服务器假死：玩家全被踢、但 QQ 机器人还在，因为它走的是独立线程）。
 * <p>
 * 判定的意义：
 * <ul>
 *   <li>{@code /状态} 不再拿卡死前的旧数据糊弄人，直接报"主线程无响应 N 秒"；</li>
 *   <li>{@code /重启} 不再傻排队等主线程（等不到的），直接走"强制重启"。</li>
 * </ul>
 */
public final class ServerHealth {

    /** 超过这个时间没有 tick，就认为卡死 */
    public static final long FROZEN_THRESHOLD_MS = 15_000L;

    private static volatile long lastTickAt = 0L;
    private static volatile int lastOnline = 0;

    private ServerHealth() {
    }

    /** 由主线程每个 tick 调用一次。 */
    public static void onTick(int online) {
        lastOnline = online;
        lastTickAt = System.currentTimeMillis();
    }

    /** 服务器起来时清一下，避免读到上一次运行的旧时间戳。 */
    public static void reset() {
        lastTickAt = 0L;
        lastOnline = 0;
    }

    /** 主线程是否已经卡死。 */
    public static boolean isFrozen() {
        long t = lastTickAt;
        if (t == 0L) {
            return false; // 还没开始 tick（正在启动），不算卡死
        }
        return System.currentTimeMillis() - t > FROZEN_THRESHOLD_MS;
    }

    /** 卡死了多少秒；没卡死返回 0。 */
    public static long frozenSeconds() {
        long t = lastTickAt;
        if (t == 0L) {
            return 0L;
        }
        long ms = System.currentTimeMillis() - t;
        return ms <= FROZEN_THRESHOLD_MS ? 0L : ms / 1000L;
    }

    /** 最后一次正常 tick 时的在线人数（卡死时用它显示"卡死前"的数字）。 */
    public static int lastOnline() {
        return lastOnline;
    }
}
