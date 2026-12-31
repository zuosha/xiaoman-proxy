// Windows 端纯逻辑测试：延迟等级 / 健康状态机 / 重启限流 / 测速计算
// 运行：node test/logic.test.js
'use strict';
const assert = require('assert');
const {
  latencyGrade,
  sparklineSegments,
  HealthMonitor,
  restartDelayMs,
  RestartLimiter,
  SpeedMeter,
  bpsToMbps,
  formatMbps,
  formatBytes,
  formatDuration,
} = require('../lib/logic.js');

let passed = 0;
function ok(name, fn) {
  fn();
  passed++;
  console.log('ok -', name);
}

ok('延迟等级边界', () => {
  assert.strictEqual(latencyGrade(0).level, 'excellent');
  assert.strictEqual(latencyGrade(80).level, 'excellent');
  assert.strictEqual(latencyGrade(81).level, 'good');
  assert.strictEqual(latencyGrade(150).level, 'good');
  assert.strictEqual(latencyGrade(151).level, 'fair');
  assert.strictEqual(latencyGrade(250).level, 'fair');
  assert.strictEqual(latencyGrade(251).level, 'poor');
  assert.strictEqual(latencyGrade(400).level, 'poor');
  assert.strictEqual(latencyGrade(401).level, 'bad');
  assert.strictEqual(latencyGrade(null).level, 'timeout');
  assert.strictEqual(latencyGrade(undefined).level, 'timeout');
  assert.strictEqual(latencyGrade(-1).level, 'timeout');
  assert.strictEqual(latencyGrade(NaN).level, 'timeout');
});

ok('历史曲线分段与归一化', () => {
  assert.deepStrictEqual(sparklineSegments([], 100, 30), []);
  assert.deepStrictEqual(sparklineSegments([null, null], 100, 30), []);
  const segs = sparklineSegments([100, 120, null, 90, 200], 100, 30, 2);
  assert.strictEqual(segs.length, 2);
  assert.strictEqual(segs[0].length, 2);
  assert.strictEqual(segs[1].length, 2);
  // 最大值在图上最高（y 最小）
  const flat = sparklineSegments([50, 50, 50], 100, 30, 2);
  assert.strictEqual(flat[0][0].y, flat[0][1].y);
  const ramp = sparklineSegments([10, 110], 100, 30, 0);
  assert.ok(ramp[0][1].y < ramp[0][0].y);
  assert.strictEqual(ramp[0][0].x, 0);
  assert.strictEqual(ramp[0][1].x, 100);
});

ok('健康状态机：连续 3 次失败才重启，成功清零', () => {
  const h = new HealthMonitor(3);
  assert.strictEqual(h.record(false, 1000).action, 'none');
  assert.strictEqual(h.record(false, 2000).action, 'none');
  assert.strictEqual(h.record(true, 3000).action, 'none');
  assert.strictEqual(h.consecutiveFails, 0);
  h.record(false, 4000);
  h.record(false, 5000);
  const r = h.record(false, 6000);
  assert.strictEqual(r.action, 'restart');
  assert.strictEqual(r.consecutiveFails, 3);
  h.reset();
  assert.strictEqual(h.consecutiveFails, 0);
  assert.strictEqual(h.record(false, 7000).action, 'none');
  assert.strictEqual(h.totalFails, 6);
  assert.strictEqual(h.lastOkAt, 3000);
});

ok('重启退避封顶 30 秒', () => {
  assert.strictEqual(restartDelayMs(0), 1000);
  assert.strictEqual(restartDelayMs(1), 2000);
  assert.strictEqual(restartDelayMs(2), 4000);
  assert.strictEqual(restartDelayMs(4), 16000);
  assert.strictEqual(restartDelayMs(5), 30000);
  assert.strictEqual(restartDelayMs(20), 30000);
});

ok('重启限流：窗口内最多 5 次，过期后恢复', () => {
  const lim = new RestartLimiter(5, 10 * 60 * 1000);
  const t0 = 1000000;
  for (let i = 0; i < 5; i++) {
    assert.strictEqual(lim.allow(t0 + i * 1000), true);
    lim.record(t0 + i * 1000);
  }
  assert.strictEqual(lim.allow(t0 + 6000), false);
  assert.strictEqual(lim.count(t0 + 6000), 5);
  // 11 分钟后旧记录全部过期
  assert.strictEqual(lim.allow(t0 + 11 * 60 * 1000), true);
  lim.reset();
  assert.strictEqual(lim.count(t0), 0);
});

ok('测速滑动窗口速率', () => {
  const m = new SpeedMeter(2000);
  // t=0 起，每 500ms 到 1MB，持续 4 秒：速率应为 2 MB/s
  for (let i = 0; i <= 8; i++) {
    m.add(i === 0 ? 0 : 1000000, i * 500);
  }
  const rate = m.rateBps(4000);
  assert.ok(Math.abs(rate - 2000000) < 1, 'rate=' + rate);
  assert.strictEqual(m.totalBytes, 8000000);
  const avg = m.averageBps(4000);
  assert.ok(Math.abs(avg - 2000000) < 1, 'avg=' + avg);
});

ok('测速慢启动后加速：窗口速率高于全程平均', () => {
  const m = new SpeedMeter(2000);
  m.add(0, 0);
  m.add(100000, 1000); // 第 1 秒只到 0.1MB
  m.add(2100000, 2000); // 第 2 秒到 2.1MB
  m.add(4100000, 3000); // 第 3 秒到 4.1MB
  assert.ok(m.rateBps(3000) > m.averageBps(3000));
});

ok('速率与流量格式化', () => {
  assert.strictEqual(bpsToMbps(1250000), 10);
  assert.strictEqual(formatMbps(1250000), '10.0 Mbps');
  assert.strictEqual(formatMbps(12500000), '100 Mbps');
  assert.strictEqual(formatMbps(0), '0 Mbps');
  assert.strictEqual(formatBytes(512), '512 B');
  assert.strictEqual(formatBytes(1536), '1.5 KB');
  assert.strictEqual(formatBytes(25 * 1024 * 1024), '25.0 MB');
  assert.strictEqual(formatDuration(45000), '45 秒');
  assert.strictEqual(formatDuration(125000), '2 分 5 秒');
  assert.strictEqual(formatDuration(3725000), '1 小时 2 分');
});

console.log('\n全部通过：' + passed + ' 项');
