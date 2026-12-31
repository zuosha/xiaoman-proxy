// 小满专线 Windows 端纯逻辑：延迟等级、健康检查状态机、重启限流、测速计算。
// 不依赖 Electron，主进程 require、渲染进程 <script> 引入、node 测试直接跑。
'use strict';

(function (global) {
  // ---------------------------------------------------------- 延迟等级
  // ms 为 null/undefined/负数视为超时。颜色只用展示馆色板里的
  // sage（好）→ 金铜（中）→ clay（差），不引入新色相。
  function latencyGrade(ms) {
    if (ms === null || ms === undefined || !isFinite(ms) || ms < 0) {
      return { level: 'timeout', label: '超时', color: '#c47b5a' };
    }
    if (ms <= 80) return { level: 'excellent', label: '极佳', color: '#9db08c' };
    if (ms <= 150) return { level: 'good', label: '良好', color: '#b3bd93' };
    if (ms <= 250) return { level: 'fair', label: '一般', color: '#c9a86a' };
    if (ms <= 400) return { level: 'poor', label: '较差', color: '#cf9668' };
    return { level: 'bad', label: '很差', color: '#c47b5a' };
  }

  // 历史曲线：把数值数组（null = 超时断点）归一化成 SVG polyline 坐标段。
  // 返回 [{x,y}...] 的段数组，断点处分段；y 越小数值越大（图上越高）。
  function sparklineSegments(values, width, height, pad) {
    pad = pad === undefined ? 2 : pad;
    var nums = values.filter(function (v) { return v !== null && v !== undefined && isFinite(v); });
    if (!values.length || !nums.length) return [];
    var max = Math.max.apply(null, nums);
    var min = Math.min.apply(null, nums);
    // 上下限留余量，避免曲线贴边；全等时画中线
    var span = max - min;
    if (span < 20) { max += 10; min = Math.max(0, min - 10); span = max - min; }
    var stepX = values.length > 1 ? (width - pad * 2) / (values.length - 1) : 0;
    var segments = [];
    var current = [];
    values.forEach(function (v, i) {
      if (v === null || v === undefined || !isFinite(v)) {
        if (current.length) segments.push(current);
        current = [];
        return;
      }
      var x = values.length > 1 ? pad + stepX * i : width / 2;
      var y = pad + (1 - (v - min) / span) * (height - pad * 2);
      current.push({ x: Math.round(x * 10) / 10, y: Math.round(y * 10) / 10 });
    });
    if (current.length) segments.push(current);
    return segments;
  }

  // ---------------------------------------------------- 健康检查状态机
  // 连续失败达到阈值才触发重启；任意一次成功清零。重启后 reset()。
  function HealthMonitor(failThreshold) {
    this.failThreshold = failThreshold || 3;
    this.consecutiveFails = 0;
    this.totalProbes = 0;
    this.totalFails = 0;
    this.lastOkAt = null;
    this.lastFailAt = null;
  }
  HealthMonitor.prototype.record = function (ok, now) {
    now = now === undefined ? Date.now() : now;
    this.totalProbes++;
    if (ok) {
      this.consecutiveFails = 0;
      this.lastOkAt = now;
      return { action: 'none', consecutiveFails: 0 };
    }
    this.totalFails++;
    this.consecutiveFails++;
    this.lastFailAt = now;
    if (this.consecutiveFails >= this.failThreshold) {
      return { action: 'restart', consecutiveFails: this.consecutiveFails };
    }
    return { action: 'none', consecutiveFails: this.consecutiveFails };
  };
  HealthMonitor.prototype.reset = function () {
    this.consecutiveFails = 0;
  };

  // ------------------------------------------------------ 重启限流退避
  // 指数退避：1s,2s,4s,8s,16s,封顶 30s
  function restartDelayMs(attempt) {
    var n = Math.max(0, attempt | 0);
    return Math.min(30000, 1000 * Math.pow(2, n));
  }

  // 滑动窗口限流：窗口内最多 max 次自动重启，防崩溃循环把机器打满。
  function RestartLimiter(maxRestarts, windowMs) {
    this.max = maxRestarts || 5;
    this.windowMs = windowMs || 10 * 60 * 1000;
    this.stamps = [];
  }
  RestartLimiter.prototype.prune = function (now) {
    var cutoff = now - this.windowMs;
    this.stamps = this.stamps.filter(function (t) { return t > cutoff; });
  };
  RestartLimiter.prototype.allow = function (now) {
    now = now === undefined ? Date.now() : now;
    this.prune(now);
    return this.stamps.length < this.max;
  };
  RestartLimiter.prototype.record = function (now) {
    now = now === undefined ? Date.now() : now;
    this.prune(now);
    this.stamps.push(now);
    return this.stamps.length;
  };
  RestartLimiter.prototype.count = function (now) {
    this.prune(now === undefined ? Date.now() : now);
    return this.stamps.length;
  };
  RestartLimiter.prototype.reset = function () {
    this.stamps = [];
  };

  // ---------------------------------------------------------- 测速计算
  // 滑动窗口速率：保留最近 windowMs 内的 (时刻, 累计字节) 采样，
  // 速率 = 窗口内字节差 / 时间差；样本不足时退化为全程平均。
  function SpeedMeter(windowMs) {
    this.windowMs = windowMs || 2000;
    this.samples = []; // {t, bytes}
    this.startAt = null;
    this.totalBytes = 0;
  }
  SpeedMeter.prototype.add = function (bytes, now) {
    now = now === undefined ? Date.now() : now;
    if (this.startAt === null) {
      this.startAt = now;
      this.samples.push({ t: now, bytes: 0 });
    }
    this.totalBytes += bytes;
    this.samples.push({ t: now, bytes: this.totalBytes });
    var cutoff = now - this.windowMs;
    while (this.samples.length > 2 && this.samples[1].t <= cutoff) {
      this.samples.shift();
    }
  };
  SpeedMeter.prototype.rateBps = function (now) {
    if (this.samples.length < 2) return 0;
    var first = this.samples[0];
    var last = this.samples[this.samples.length - 1];
    var dt = (last.t - first.t) / 1000;
    if (dt <= 0) return 0;
    return (last.bytes - first.bytes) / dt;
  };
  // 全程平均（测速最终结果用这个，含慢启动，偏保守但真实）
  SpeedMeter.prototype.averageBps = function (now) {
    if (this.startAt === null) return 0;
    now = now === undefined ? Date.now() : now;
    var dt = (now - this.startAt) / 1000;
    if (dt <= 0) return 0;
    return this.totalBytes / dt;
  };

  function bpsToMbps(bps) {
    return (bps * 8) / 1e6;
  }

  function formatMbps(bps) {
    if (!bps || !isFinite(bps) || bps < 0) return '0 Mbps';
    var mbps = bpsToMbps(bps);
    if (mbps >= 100) return mbps.toFixed(0) + ' Mbps';
    if (mbps >= 10) return mbps.toFixed(1) + ' Mbps';
    return mbps.toFixed(2) + ' Mbps';
  }

  function formatBytes(bytes) {
    if (!bytes || bytes < 0) return '0 B';
    var units = ['B', 'KB', 'MB', 'GB'];
    var i = 0;
    var v = bytes;
    while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
    return (i === 0 ? String(Math.round(v)) : v.toFixed(1)) + ' ' + units[i];
  }

  function formatDuration(ms) {
    if (!ms || ms < 0) return '0 秒';
    var s = Math.floor(ms / 1000);
    var h = Math.floor(s / 3600);
    var m = Math.floor((s % 3600) / 60);
    var sec = s % 60;
    if (h > 0) return h + ' 小时 ' + m + ' 分';
    if (m > 0) return m + ' 分 ' + sec + ' 秒';
    return sec + ' 秒';
  }

  var api = {
    latencyGrade: latencyGrade,
    sparklineSegments: sparklineSegments,
    HealthMonitor: HealthMonitor,
    restartDelayMs: restartDelayMs,
    RestartLimiter: RestartLimiter,
    SpeedMeter: SpeedMeter,
    bpsToMbps: bpsToMbps,
    formatMbps: formatMbps,
    formatBytes: formatBytes,
    formatDuration: formatDuration,
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    global.XiaomanLogic = api;
  }
})(typeof window !== 'undefined' ? window : globalThis);
