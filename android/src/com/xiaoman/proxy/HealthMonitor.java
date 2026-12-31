package com.xiaoman.proxy;

/**
 * 健康检查状态机（纯 Java，可单测）：周期经代理探测，连续失败达阈值触发
 * 自动重启内核；重启有冷却期，避免网络真断时疯狂重启。
 */
public final class HealthMonitor {

    public enum Action { NONE, RESTART }

    public static final int FAIL_THRESHOLD = 3;
    public static final long RESTART_COOLDOWN_MS = 120_000L;

    private int consecutiveFailures;
    private long lastRestartAtMs = -RESTART_COOLDOWN_MS;
    private int restartCount;

    /** 记录一次探测结果，返回是否应立即重启内核。 */
    public synchronized Action onProbeResult(boolean success, long nowMs) {
        if (success) {
            consecutiveFailures = 0;
            return Action.NONE;
        }
        consecutiveFailures++;
        if (consecutiveFailures >= FAIL_THRESHOLD
                && nowMs - lastRestartAtMs >= RESTART_COOLDOWN_MS) {
            lastRestartAtMs = nowMs;
            consecutiveFailures = 0;
            restartCount++;
            return Action.RESTART;
        }
        return Action.NONE;
    }

    /** 手动启停/切网重连后清零失败计数（不重置冷却与重启次数）。 */
    public synchronized void resetFailures() {
        consecutiveFailures = 0;
    }

    public synchronized int consecutiveFailures() {
        return consecutiveFailures;
    }

    public synchronized int restartCount() {
        return restartCount;
    }
}
