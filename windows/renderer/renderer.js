// 小满专线渲染进程：只负责显示和把点击转发给主进程。
// 数值用 tabular 数字 + 滚动插值动画，变化时不抖。
'use strict';

const $ = (id) => document.getElementById(id);
const L = window.XiaomanLogic;

let state = null;
let showImport = false; // 重新导入时临时显示导入面板
let busy = false; // 等主进程操作完成期间防连点
let probing = false;
let speedUi = { running: false, phase: null, downBps: null, upBps: null, samples: [] };

const STATUS_TEXT = {
  idle: '未连接',
  connecting: '连接中…',
  connected: '已连接',
  reconnecting: '重连中…',
  stopping: '断开中…',
  error: '出错',
};

const MODE_HINT = {
  rule: '规则模式：国内网站直连，国外走代理。日常推荐。',
  global: '全局模式：除局域网外全部走代理。',
};

// ------------------------------------------------------ 数字滚动插值
function makeNumberAnimator(el, format) {
  let current = null;
  let target = null;
  let raf = null;
  function frame(startAt, from) {
    const t = Math.min(1, (performance.now() - startAt) / 320);
    const eased = 1 - Math.pow(1 - t, 3);
    current = from + (target - from) * eased;
    el.textContent = format(current);
    if (t < 1) {
      raf = requestAnimationFrame(() => frame(startAt, from));
    } else {
      raf = null;
      current = target;
      el.textContent = format(current);
    }
  }
  return {
    set(value) {
      if (value === null || value === undefined || !isFinite(value)) {
        if (raf) cancelAnimationFrame(raf);
        raf = null;
        current = null;
        target = null;
        el.textContent = '—';
        return;
      }
      if (current === null) {
        current = value;
        target = value;
        el.textContent = format(value);
        return;
      }
      if (value === target) return;
      target = value;
      if (raf) cancelAnimationFrame(raf);
      raf = requestAnimationFrame(() => frame(performance.now(), current));
    },
  };
}

const latencyAnimator = makeNumberAnimator($('latency-tcp'), (v) => String(Math.round(v)));
const speedAnimator = makeNumberAnimator($('speed-down'), (v) =>
  v >= 100 ? v.toFixed(0) : v.toFixed(1)
);

// ------------------------------------------------------ sparkline
const SVG_NS = 'http://www.w3.org/2000/svg';
function renderSpark(svg, values) {
  while (svg.firstChild) svg.removeChild(svg.firstChild);
  const segments = L.sparklineSegments(values, 160, 36, 3);
  for (const seg of segments) {
    if (seg.length > 1) {
      const fill = document.createElementNS(SVG_NS, 'polygon');
      const pts = seg.map((p) => p.x + ',' + p.y).join(' ');
      fill.setAttribute(
        'points',
        seg[0].x + ',36 ' + pts + ' ' + seg[seg.length - 1].x + ',36'
      );
      fill.setAttribute('class', 'spark-fill');
      svg.appendChild(fill);
    }
    const line = document.createElementNS(SVG_NS, 'polyline');
    line.setAttribute('points', seg.map((p) => p.x + ',' + p.y).join(' '));
    svg.appendChild(line);
  }
}

function fmtMs(ms) {
  return ms === null || ms === undefined ? '—' : Math.round(ms) + ' ms';
}
function fmtMbps(bps) {
  return bps === null || bps === undefined ? '—' : L.formatMbps(bps);
}

function statusSub() {
  if (!state) return '';
  switch (state.status) {
    case 'idle':
      return '点按开关开启专线';
    case 'connecting':
      return '正在建立加密隧道…';
    case 'reconnecting':
      return '检测到断线，正在自动恢复' +
        (state.health.autoRestartCount ? '（第 ' + state.health.autoRestartCount + ' 次）' : '');
    case 'stopping':
      return '正在断开并恢复路由…';
    case 'error':
      return '点按开关重试，或查看下方日志';
    case 'connected': {
      const parts = [];
      if (state.nodeName) parts.push(state.nodeName);
      if (state.connectedSince) {
        parts.push('已运行 ' + L.formatDuration(Date.now() - state.connectedSince));
      }
      if (state.health.consecutiveFails > 0) {
        parts.push(
          '健康探测失败 ' + state.health.consecutiveFails + '/' + state.health.failThreshold
        );
      } else if (state.health.lastOkAt) {
        parts.push('健康正常');
      }
      return parts.join(' · ');
    }
    default:
      return '';
  }
}

function render() {
  if (!state) return;
  const hasNode = state.hasNode;
  const importing = !hasNode || showImport;

  $('import-panel').hidden = !importing;
  $('main-panel').hidden = importing;
  $('import-title').textContent = hasNode ? '重新导入节点' : '导入节点';
  $('import-cancel').hidden = !hasNode;
  $('version-badge').textContent = 'v' + state.version;

  const adminBlocked = state.isWindows && state.adminChecked && !state.isAdmin;
  $('admin-warning').hidden = !adminBlocked;

  const running =
    state.status === 'connected' ||
    state.status === 'connecting' ||
    state.status === 'reconnecting';
  const transitioning =
    state.status === 'connecting' ||
    state.status === 'reconnecting' ||
    state.status === 'stopping';

  // 大开关状态动效
  const stage = $('power-stage');
  stage.className = 'power-stage is-' + state.status;
  const power = $('power-btn');
  const adminPending = state.isWindows && !state.adminChecked;
  power.disabled = busy || adminBlocked || adminPending || state.status === 'stopping';
  power.title = adminBlocked
    ? '需要管理员权限才能开启 TUN'
    : running
      ? '点按断开'
      : '点按连接';

  $('status-text').textContent = STATUS_TEXT[state.status] || state.status;
  $('status-sub').textContent = statusSub();
  $('node-name').textContent = state.nodeName || '我的服务器';
  const dot = $('node-dot');
  dot.className =
    'node-dot' +
    (state.status === 'connected' ? ' on' : transitioning ? ' busy' : '');

  // 模式
  $('mode-rule').classList.toggle('active', state.mode === 'rule');
  $('mode-global').classList.toggle('active', state.mode === 'global');
  document.querySelector('.segmented').classList.toggle('global', state.mode === 'global');
  $('mode-rule').disabled = busy || transitioning;
  $('mode-global').disabled = busy || transitioning;
  $('mode-hint').textContent = MODE_HINT[state.mode] || '';

  $('reimport-btn').disabled = busy;
  $('clear-btn').disabled = busy || speedUi.running;

  // 延迟卡
  const lat = state.latency;
  latencyAnimator.set(lat.tcp);
  const grade = L.latencyGrade(lat.tcp);
  const hasLatency = lat.tcpHistory.length > 0;
  $('latency-grade').textContent = hasLatency ? grade.label : '未测';
  $('latency-grade').style.color = hasLatency ? grade.color : '';
  $('latency-grade').style.borderColor = hasLatency ? grade.color + '66' : '';
  $('latency-dot').style.background = hasLatency ? grade.color : '';
  $('latency-tcp-row').textContent = fmtMs(lat.tcp);
  $('latency-proxy-row').textContent =
    state.status === 'connected' ? fmtMs(lat.proxy) : '未连接';
  renderSpark($('latency-spark'), lat.tcpHistory);
  $('probe-btn').disabled = probing || !hasNode;
  $('probe-btn').textContent = probing ? '探测中…' : '立即测延迟';

  // 测速卡
  renderSpeed();

  // 错误
  const showError = state.status === 'error' && Boolean(state.error);
  $('error-panel').hidden = !showError;
  if (showError) {
    $('error-text').textContent = state.error;
    const log = $('log-tail');
    log.hidden = !state.logTail;
    log.textContent = state.logTail || '';
    log.scrollTop = log.scrollHeight;
  }
}

function renderSpeed() {
  const result = state && state.speed ? state.speed.result : null;
  const downBps = speedUi.running
    ? speedUi.downBps
    : result
      ? result.downBps
      : null;
  const upBps = speedUi.running ? speedUi.upBps : result ? result.upBps : null;

  speedAnimator.set(downBps === null || downBps === undefined ? null : L.bpsToMbps(downBps));
  $('speed-down-row').textContent = fmtMbps(downBps);
  $('speed-up-row').textContent = fmtMbps(upBps);
  renderSpark($('speed-spark'), speedUi.samples);

  const phase = $('speed-phase');
  if (speedUi.running) {
    phase.textContent = speedUi.phase === 'up' ? '上传中' : '下载中';
    phase.style.color = 'var(--amber)';
    phase.style.borderColor = 'rgba(217,164,65,.5)';
  } else if (result && result.error) {
    phase.textContent = result.downBps ? '上传失败' : '失败';
    phase.title = result.error;
    phase.style.color = 'var(--error)';
    phase.style.borderColor = 'rgba(209,96,79,.5)';
  } else if (result && result.cancelled) {
    phase.textContent = '已取消';
    phase.style.color = '';
    phase.style.borderColor = '';
  } else if (result && result.at) {
    phase.textContent = '已测';
    phase.style.color = 'var(--accent)';
    phase.style.borderColor = 'rgba(201,168,106,.5)';
  } else {
    phase.textContent = '未测';
    phase.style.color = '';
    phase.style.borderColor = '';
  }

  const btn = $('speed-btn');
  if (speedUi.running) {
    btn.textContent = '取消测速';
    btn.disabled = false;
  } else {
    btn.textContent = result && result.at ? '重新测速' : '开始测速';
    btn.disabled = !state || state.status !== 'connected';
    btn.title = btn.disabled ? '先开启连接再测速' : '';
  }
  if (!speedUi.running) $('speed-bar').style.width = '0%';
}

async function act(fn) {
  if (busy) return null;
  busy = true;
  render();
  try {
    const result = await fn();
    if (result && result.state) state = result.state;
    return result;
  } finally {
    busy = false;
    render();
  }
}

// ------------------------------------------------------ 事件
$('power-btn').addEventListener('click', async () => {
  const running =
    state.status === 'connected' ||
    state.status === 'connecting' ||
    state.status === 'reconnecting';
  await act(() => window.xiaoman.setPower(!running));
});

$('mode-rule').addEventListener('click', async () => {
  if (state.mode !== 'rule') await act(() => window.xiaoman.setMode('rule'));
});
$('mode-global').addEventListener('click', async () => {
  if (state.mode !== 'global') await act(() => window.xiaoman.setMode('global'));
});

$('import-btn').addEventListener('click', async () => {
  const link = $('link-input').value.trim();
  $('import-error').hidden = true;
  const result = await act(() => window.xiaoman.importLink(link));
  if (result && result.ok) {
    $('link-input').value = '';
    showImport = false;
    render();
  } else if (result) {
    const err = $('import-error');
    err.textContent = result.error || '导入失败，请检查链接';
    err.hidden = false;
  }
});

$('import-cancel').addEventListener('click', () => {
  showImport = false;
  $('import-error').hidden = true;
  render();
});

$('reimport-btn').addEventListener('click', () => {
  showImport = true;
  $('link-input').value = '';
  $('import-error').hidden = true;
  render();
  $('link-input').focus();
});

$('clear-btn').addEventListener('click', async () => {
  if (!window.confirm('确定清除已保存的节点吗？连接会同时断开。')) return;
  showImport = false;
  await act(() => window.xiaoman.clearNode());
});

$('probe-btn').addEventListener('click', async () => {
  if (probing) return;
  probing = true;
  render();
  try {
    const result = await window.xiaoman.probeLatency();
    if (result && result.state) state = result.state;
  } finally {
    probing = false;
    render();
  }
});

$('speed-btn').addEventListener('click', async () => {
  if (speedUi.running) {
    await window.xiaoman.speedtestCancel();
    return;
  }
  speedUi = { running: true, phase: 'down', downBps: null, upBps: null, samples: [] };
  renderSpeed();
  try {
    const result = await window.xiaoman.speedtestStart();
    if (result && result.state) state = result.state;
  } finally {
    speedUi.running = false;
    speedUi.phase = null;
    render();
  }
});

window.xiaoman.onSpeedProgress((p) => {
  if (p.phase === 'down' || p.phase === 'up') {
    speedUi.running = true;
    speedUi.phase = p.phase;
    if (p.phase === 'down') {
      speedUi.downBps = p.avgBps !== undefined ? p.avgBps : p.bps;
    } else {
      if (p.downBps !== undefined) speedUi.downBps = p.downBps;
      if (p.avgBps !== undefined) speedUi.upBps = p.avgBps;
    }
    if (p.bps !== undefined) {
      speedUi.samples.push(L.bpsToMbps(p.bps));
      if (speedUi.samples.length > 48) speedUi.samples.shift();
    }
    if (p.totalBytes) {
      $('speed-bar').style.width =
        Math.min(100, Math.round((p.bytes / p.totalBytes) * 100)) + '%';
    }
    renderSpeed();
  } else if (p.phase === 'done') {
    speedUi.downBps = p.downBps;
    speedUi.upBps = p.upBps;
    speedUi.running = false;
    renderSpeed();
  } else if (p.phase === 'cancelled' || p.phase === 'error') {
    speedUi.running = false;
    renderSpeed();
  }
});

// 日志面板
async function refreshLogs() {
  const view = $('log-view');
  try {
    const r = await window.xiaoman.getLogs();
    view.textContent = r.text || '（暂无日志）';
    view.scrollTop = view.scrollHeight;
  } catch (e) {
    view.textContent = '读取日志失败：' + e.message;
  }
}
$('log-toggle').addEventListener('click', () => {
  const panel = $('log-panel');
  panel.hidden = !panel.hidden;
  $('log-toggle').classList.toggle('on', !panel.hidden);
  if (!panel.hidden) refreshLogs();
});
$('log-refresh').addEventListener('click', refreshLogs);
$('log-open-dir').addEventListener('click', () => window.xiaoman.openLogDir());

window.xiaoman.onState((next) => {
  state = next;
  render();
});

// 已运行时长每秒刷新（只改副标题，不整页重渲染）
setInterval(() => {
  if (state && state.status === 'connected') {
    $('status-sub').textContent = statusSub();
  }
}, 1000);

window.xiaoman.getState().then((initial) => {
  state = initial;
  render();
});
