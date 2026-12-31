package com.xiaoman.proxy;

/** HealthMonitor / Latency 纯 JVM 单元测试。运行：./test.sh */
public final class CoreLogicTest {

    private static int passed = 0;

    public static void main(String[] args) {
        healthMonitor();
        latencyGrade();
        latencyHistory();
        formatMbps();
        System.out.println("CORE LOGIC TESTS PASSED (" + passed + " checks)");
    }

    private static void healthMonitor() {
        HealthMonitor monitor = new HealthMonitor();
        long t = 1_000_000L;
        check(monitor.onProbeResult(false, t) == HealthMonitor.Action.NONE,
                "失败1次不重启");
        check(monitor.onProbeResult(false, t + 30_000) == HealthMonitor.Action.NONE,
                "失败2次不重启");
        check(monitor.onProbeResult(true, t + 60_000) == HealthMonitor.Action.NONE,
                "成功清零");
        checkEquals(0, monitor.consecutiveFailures(), "成功后失败计数为0");
        monitor.onProbeResult(false, t + 90_000);
        monitor.onProbeResult(false, t + 120_000);
        check(monitor.onProbeResult(false, t + 150_000)
                        == HealthMonitor.Action.RESTART,
                "连续失败3次触发重启");
        checkEquals(1, monitor.restartCount(), "重启次数+1");
        checkEquals(0, monitor.consecutiveFailures(), "重启后失败计数清零");
        // 冷却期内再连败3次不重复重启
        monitor.onProbeResult(false, t + 180_000);
        monitor.onProbeResult(false, t + 210_000);
        check(monitor.onProbeResult(false, t + 240_000)
                        == HealthMonitor.Action.NONE,
                "冷却期内不重复重启");
        // 冷却过后（距上次重启>120s）且仍连败则再重启
        check(monitor.onProbeResult(false, t + 300_000)
                        == HealthMonitor.Action.RESTART,
                "冷却过后连败再重启");
        checkEquals(2, monitor.restartCount(), "重启次数累计");
        monitor.resetFailures();
        checkEquals(0, monitor.consecutiveFailures(), "resetFailures 清零");
    }

    private static void latencyGrade() {
        check(Latency.grade(-1) == Latency.Grade.FAILED, "负数=不通");
        check(Latency.grade(0) == Latency.Grade.EXCELLENT, "0ms 极佳");
        check(Latency.grade(79) == Latency.Grade.EXCELLENT, "79ms 极佳");
        check(Latency.grade(80) == Latency.Grade.GOOD, "80ms 良好");
        check(Latency.grade(149) == Latency.Grade.GOOD, "149ms 良好");
        check(Latency.grade(150) == Latency.Grade.FAIR, "150ms 一般");
        check(Latency.grade(299) == Latency.Grade.FAIR, "299ms 一般");
        check(Latency.grade(300) == Latency.Grade.POOR, "300ms 较差");
        checkEquals("不通", Latency.gradeLabel(-5), "等级文案 不通");
        checkEquals("极佳", Latency.gradeLabel(50), "等级文案 极佳");
    }

    private static void latencyHistory() {
        Latency.History history = new Latency.History();
        checkEquals(-1L, history.latest(), "空历史 latest=-1");
        for (int i = 0; i < 40; i++) {
            history.add(i);
        }
        checkEquals(Latency.HISTORY_MAX, history.snapshot().size(),
                "历史上限30");
        checkEquals(39L, history.latest(), "latest 为最近一次");
        checkEquals(10L, history.snapshot().get(0), "旧记录被挤出");
        history.clear();
        checkEquals(0, history.snapshot().size(), "clear 后为空");
    }

    private static void formatMbps() {
        checkEquals("100 Mbps", Latency.formatMbps(12_500_000), "100Mbps 格式");
        checkEquals("8.0 Mbps", Latency.formatMbps(1_000_000), "8Mbps 格式");
        checkEquals("800 Kbps", Latency.formatMbps(100_000), "Kbps 格式");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label + " 失败");
        }
        passed++;
        System.out.println("ok - " + label);
    }

    private static void checkEquals(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(
                    label + ": 期望 <" + expected + "> 实际 <" + actual + ">");
        }
        passed++;
        System.out.println("ok - " + label);
    }
}
