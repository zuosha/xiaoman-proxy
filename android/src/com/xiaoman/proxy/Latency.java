package com.xiaoman.proxy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** 延迟等级与历史记录（纯 Java，可单测）。失败记 -1。 */
public final class Latency {

    public enum Grade { EXCELLENT, GOOD, FAIR, POOR, FAILED }

    public static final int HISTORY_MAX = 30;

    private Latency() {
    }

    public static Grade grade(long ms) {
        if (ms < 0) {
            return Grade.FAILED;
        }
        if (ms < 80) {
            return Grade.EXCELLENT;
        }
        if (ms < 150) {
            return Grade.GOOD;
        }
        if (ms < 300) {
            return Grade.FAIR;
        }
        return Grade.POOR;
    }

    public static String gradeLabel(long ms) {
        switch (grade(ms)) {
            case EXCELLENT:
                return "极佳";
            case GOOD:
                return "良好";
            case FAIR:
                return "一般";
            case POOR:
                return "较差";
            default:
                return "不通";
        }
    }

    /** 最近 HISTORY_MAX 次延迟（毫秒，-1=失败），线程安全。 */
    public static final class History {
        private final ArrayDeque<Long> values = new ArrayDeque<>();

        public synchronized void add(long ms) {
            values.addLast(ms);
            while (values.size() > HISTORY_MAX) {
                values.removeFirst();
            }
        }

        public synchronized List<Long> snapshot() {
            return new ArrayList<>(values);
        }

        public synchronized long latest() {
            Long last = values.peekLast();
            return last == null ? -1L : last;
        }

        public synchronized void clear() {
            values.clear();
        }
    }

    /** 速度格式化：bytes/s → "12.3 Mbps" / "856 Kbps"。 */
    public static String formatMbps(double bytesPerSecond) {
        double mbps = bytesPerSecond * 8.0 / 1_000_000.0;
        if (mbps >= 10) {
            return String.format(java.util.Locale.ROOT, "%.0f Mbps", mbps);
        }
        if (mbps >= 1) {
            return String.format(java.util.Locale.ROOT, "%.1f Mbps", mbps);
        }
        return String.format(java.util.Locale.ROOT, "%.0f Kbps", mbps * 1000.0);
    }
}
