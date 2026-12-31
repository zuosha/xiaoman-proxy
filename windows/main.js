// 小满专线 Windows 端主进程
// 只做一件事：把用户粘贴的 vless:// Reality 链接转成 sing-box 配置，
// 以管理员权限拉起打包内的 sing-box.exe（TUN 模式），一键开关。
// 第二版新增：健康检查自愈（经代理探测，连续失败自动重启核心）、
// sing-box 意外退出自动拉起（限次退避）、日志落盘、延迟显示、网速测试。
'use strict';

const {
  app,
  BrowserWindow,
  Tray,
  Menu,
  dialog,
  ipcMain,
  nativeImage,
  shell,
  powerMonitor,
} = require('electron');
const { spawn, execFile } = require('child_process');
const fs = require('fs');
const path = require('path');
const net = require('net');
const dns = require('dns');
const https = require('https');

// shared/config.js 由 scripts/sync-shared.js 从 ../shared/config.js 同步进来，
// 打包时随应用一起进 asar（见 build.sh）。不要直接改 windows/shared/ 下的副本。
const { parseVlessLink, buildConfig } = require('./shared/config.js');
const {
  HealthMonitor,
  RestartLimiter,
  restartDelayMs,
  SpeedMeter,
} = require('./lib/logic.js');

app.setName('小满专线');

const IS_WINDOWS = process.platform === 'win32';
const ELEVATED_FLAG = '--elevated-attempted';
const VERSION = require('./package.json').version;

// 健康检查：连接后每 30 秒经代理探测 generate_204（TUN 全流量下主进程
// 的请求同样进 TUN，gstatic 不在国内规则里，必然走代理），超时 5 秒，
// 连续 3 次失败判定“连着但没网”（半开连接/NAT 失效/切网/休眠唤醒），
// 自动重启 sing-box——等价于用户手动断开重连。
const HEALTH_INTERVAL_MS = 30000;
const HEALTH_FIRST_DELAY_MS = 6000;
const HEALTH_TIMEOUT_MS = 5000;
const HEALTH_FAIL_THRESHOLD = 3;
const HEALTH_URL = 'https://www.gstatic.com/generate_204';

// 延迟：TCP 直连节点计时（TUN 开启时靠配置里的服务器直连规则绕开代理），
// 代理延迟复用健康探测的往返时间。
const LATENCY_INTERVAL_MS = 10000;
const LATENCY_TIMEOUT_MS = 5000;
const LATENCY_HISTORY_MAX = 30;

// 测速：Cloudflare 公开端点，经代理。下载 25MB + 上传 10MB。
const SPEED_DOWN_BYTES = 25000000;
const SPEED_UP_BYTES = 10000000;
const SPEED_TIMEOUT_MS = 90000;

// ---------------------------------------------------------------- 状态
// settings: { link: string|null, mode: 'rule'|'global' }，只存 userData，不进包。
let settings = { link: null, mode: 'rule' };
let nodeName = null;
let status = 'idle'; // idle | connecting | connected | reconnecting | stopping | error
let lastError = '';
let logTail = []; // sing-box 最近日志（只在本机界面显示）
let isAdmin = !IS_WINDOWS; // 非 Windows（开发环境）不拦；Windows 上启动时检测
let adminChecked = !IS_WINDOWS;

let mainWindow = null;
let tray = null;
let core = null; // sing-box 子进程
let coreExitPromise = null;
let stoppingCore = false; // 主动停止中（区别于意外退出）
let connectedTimer = null;
let connectedSince = null;
let userWantsOn = false; // 用户期望状态：自动拉起只在这个为 true 时发生
let quitting = false;
let quitCleanupDone = false;

const health = new HealthMonitor(HEALTH_FAIL_THRESHOLD);
const restartLimiter = new RestartLimiter(5, 10 * 60 * 1000);
let healthTimer = null;
let healthFirstTimer = null;
let healthProbing = false;
let restartTimer = null;
let autoRestartCount = 0;

let latencyTimer = null;
let latencyProbing = false;
let lastResolvedServerIp = null; // 节点是域名时缓存解析结果，代理挂了也能测
const latency = {
  tcp: null, // 最近一次 TCP 直连节点毫秒，null=超时/未测
  proxy: null, // 最近一次经代理 HTTP 探测毫秒
  tcpHistory: [],
  proxyHistory: [],
  updatedAt: null,
};

let speedTest = null; // { cancelled, req, phase, downBps, upBps }
let lastSpeedResult = null; // { downBps, upBps, at, cancelled }

// 核心启停串行化，避免健康重启和用户点击打架
let coreOpChain = Promise.resolve();
function coreOp(fn) {
  const p = coreOpChain.then(fn, fn);
  coreOpChain = p.catch(() => {});
  return p;
}

function settingsPath() {
  return path.join(app.getPath('userData'), 'settings.json');
}
function configPath() {
  return path.join(app.getPath('userData'), 'config.json');
}
function logsDir() {
  return path.join(app.getPath('userData'), 'logs');
}
function singBoxPath() {
  // 打包后 sing-box.exe 在 resources/ 下（extraResource）；开发时在 build-resources/
  if (app.isPackaged) return path.join(process.resourcesPath, 'sing-box.exe');
  return path.join(__dirname, 'build-resources', 'sing-box.exe');
}
function iconPath() {
  if (app.isPackaged) return path.join(process.resourcesPath, 'icon.png');
  return path.join(__dirname, 'assets', 'icon.png');
}

// ------------------------------------------------------------ 日志落盘
// %APPDATA%\小满专线\logs\app-YYYYMMDD.log，按天分文件，保留 7 天。
// 只写本机；不记录节点链接/UUID。sing-box 自身日志可能含访问域名，
// 和 config.json 一样不要把数据目录外发。
function logFilePath(date) {
  const d = date || new Date();
  const ymd =
    d.getFullYear() +
    String(d.getMonth() + 1).padStart(2, '0') +
    String(d.getDate()).padStart(2, '0');
  return path.join(logsDir(), 'app-' + ymd + '.log');
}

// sing-box info 日志量不小，攒 1 秒批量落盘，避免逐行同步写卡主进程
let logBuffer = [];
let logFlushTimer = null;
function writeLog(tag, message) {
  const now = new Date();
  const ts = now.toISOString().slice(0, 10) + ' ' + now.toTimeString().slice(0, 8);
  logBuffer.push('[' + ts + '] [' + tag + '] ' + message);
  if (!logFlushTimer) {
    logFlushTimer = setTimeout(flushLog, 1000);
    if (logFlushTimer.unref) logFlushTimer.unref();
  }
}
function flushLog() {
  logFlushTimer = null;
  if (!logBuffer.length) return;
  const lines = logBuffer;
  logBuffer = [];
  try {
    fs.mkdirSync(logsDir(), { recursive: true });
    fs.appendFileSync(logFilePath(), lines.join('\n') + '\n', 'utf8');
  } catch (e) {
    /* 日志写失败不能影响主功能 */
  }
}

function pruneLogs() {
  try {
    const dir = logsDir();
    if (!fs.existsSync(dir)) return;
    const cutoff = Date.now() - 7 * 24 * 3600 * 1000;
    for (const name of fs.readdirSync(dir)) {
      if (!/^app-\d{8}\.log$/.test(name)) continue;
      const file = path.join(dir, name);
      if (fs.statSync(file).mtimeMs < cutoff) fs.unlinkSync(file);
    }
  } catch (e) {
    /* ignore */
  }
}

function readLogTail(maxBytes) {
  try {
    const file = logFilePath();
    if (!fs.existsSync(file)) return '（今天还没有日志）';
    const size = fs.statSync(file).size;
    const start = Math.max(0, size - (maxBytes || 65536));
    const fd = fs.openSync(file, 'r');
    const buf = Buffer.alloc(size - start);
    fs.readSync(fd, buf, 0, buf.length, start);
    fs.closeSync(fd);
    return buf.toString('utf8');
  } catch (e) {
    return '读取日志失败：' + e.message;
  }
}

function loadSettings() {
  try {
    const raw = fs.readFileSync(settingsPath(), 'utf8');
    const data = JSON.parse(raw);
    if (data && typeof data === 'object') {
      settings.link = typeof data.link === 'string' && data.link ? data.link : null;
      settings.mode = data.mode === 'global' ? 'global' : 'rule';
    }
  } catch (e) {
    // 首次打开或文件损坏：按无节点处理
    settings = { link: null, mode: 'rule' };
  }
  refreshNodeName();
}

function saveSettings() {
  const file = settingsPath();
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const tmp = file + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(settings, null, 2), 'utf8');
  fs.renameSync(tmp, file);
}

function refreshNodeName() {
  nodeName = null;
  if (settings.link) {
    try {
      nodeName = parseVlessLink(settings.link).name;
    } catch (e) {
      nodeName = null;
    }
  }
}

function publicState() {
  // 注意：不把链接/UUID/IP 发给渲染进程，界面只需要节点名和数值。
  return {
    hasNode: Boolean(settings.link),
    nodeName,
    mode: settings.mode,
    status,
    error: lastError,
    logTail: logTail.slice(-30).join('\n'),
    isAdmin,
    adminChecked,
    isWindows: IS_WINDOWS,
    version: VERSION,
    connectedSince,
    latency: {
      tcp: latency.tcp,
      proxy: latency.proxy,
      tcpHistory: latency.tcpHistory.slice(),
      proxyHistory: latency.proxyHistory.slice(),
      updatedAt: latency.updatedAt,
    },
    health: {
      consecutiveFails: health.consecutiveFails,
      failThreshold: HEALTH_FAIL_THRESHOLD,
      lastOkAt: health.lastOkAt,
      autoRestartCount,
    },
    speed: {
      running: Boolean(speedTest),
      phase: speedTest ? speedTest.phase : null,
      result: lastSpeedResult,
    },
  };
}

function pushState() {
  const state = publicState();
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send('state-changed', state);
  }
  updateTrayMenu();
}

function setStatus(next, error) {
  status = next;
  if (error !== undefined) lastError = error;
  pushState();
}

// ------------------------------------------------------- 管理员权限检测
function checkAdmin() {
  return new Promise((resolve) => {
    if (!IS_WINDOWS) return resolve(true);
    // net session 只有管理员能成功执行，是最常用的土办法。
    execFile('net', ['session'], { windowsHide: true }, (err) => {
      if (!err) return resolve(true);
      // 兜底：PowerShell 查当前身份是否在管理员组（net 命令异常时）
      const ps =
        '([Security.Principal.WindowsPrincipal]' +
        '[Security.Principal.WindowsIdentity]::GetCurrent())' +
        '.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)';
      execFile(
        'powershell.exe',
        ['-NoProfile', '-NonInteractive', '-Command', ps],
        { windowsHide: true },
        (err2, stdout) => resolve(!err2 && String(stdout).trim() === 'True')
      );
    });
  });
}

function psQuote(s) {
  return "'" + String(s).replace(/'/g, "''") + "'";
}

// 以管理员身份重启自身。成功拉起新进程返回 true；用户在 UAC 点“否”返回 false。
function relaunchAsAdmin() {
  return new Promise((resolve) => {
    const exe = process.execPath;
    // 开发环境下 argv[1] 是应用目录，必须带上；打包后 argv[1..] 是用户参数。
    const args = process.argv.slice(1).filter((a) => a !== ELEVATED_FLAG);
    args.push(ELEVATED_FLAG);
    let cmd = 'Start-Process -FilePath ' + psQuote(exe) + ' -Verb RunAs';
    if (args.length) {
      cmd += ' -ArgumentList ' + args.map(psQuote).join(',');
    }
    const child = spawn(
      'powershell.exe',
      ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command', cmd],
      { windowsHide: true }
    );
    child.on('error', () => resolve(false));
    child.on('exit', (code) => resolve(code === 0));
  });
}

async function ensureAdmin() {
  isAdmin = await checkAdmin();
  adminChecked = true;
  pushState();
  if (isAdmin || !IS_WINDOWS) return;
  if (process.argv.includes(ELEVATED_FLAG)) {
    // 已经提权重启过一次还是非管理员：不再循环弹窗，界面上禁用开关并说明。
    setStatus(status, '需要管理员权限才能开启 TUN，请右键以管理员身份运行');
    return;
  }
  const { response } = await dialog.showMessageBox(mainWindow, {
    type: 'info',
    title: '需要管理员权限',
    message: '小满专线需要管理员权限',
    detail:
      'TUN 模式要创建虚拟网卡并改路由，必须以管理员身份运行。\n' +
      '点“以管理员重启”后，在系统弹窗里点“是”即可。',
    buttons: ['以管理员重启', '暂不'],
    defaultId: 0,
    cancelId: 1,
    noLink: true,
  });
  if (response !== 0) {
    setStatus(status, '需要管理员权限才能开启 TUN');
    return;
  }
  const ok = await relaunchAsAdmin();
  if (ok) {
    // 新的管理员进程已拉起，退出当前这个。
    quitCleanupDone = true;
    app.quit();
  } else {
    setStatus(status, '需要管理员权限才能开启 TUN（提权被拒绝）');
  }
}

// ------------------------------------------------------------ sing-box
function appendLog(chunk) {
  const text = String(chunk);
  for (const line of text.split(/\r?\n/)) {
    if (!line.trim()) continue;
    logTail.push(line);
    if (logTail.length > 80) logTail.shift();
    writeLog('core', line);
    if ((status === 'connecting' || status === 'reconnecting') && /started/i.test(line)) {
      markConnected();
    }
  }
  if (status === 'error' || status === 'connecting' || status === 'reconnecting') pushState();
}

function markConnected() {
  if (connectedTimer) {
    clearTimeout(connectedTimer);
    connectedTimer = null;
  }
  if (!core) return;
  if (status !== 'connecting' && status !== 'reconnecting') return;
  connectedSince = Date.now();
  health.reset();
  writeLog('app', '已连接（模式 ' + settings.mode + '）');
  setStatus('connected', '');
  startHealthChecks();
  probeTcpLatency();
}

function startCore() {
  if (core) return { ok: true };
  if (IS_WINDOWS && !adminChecked) {
    return { ok: false, error: '正在检测管理员权限，稍等一下' };
  }
  if (IS_WINDOWS && !isAdmin) {
    return { ok: false, error: '需要管理员权限才能开启 TUN' };
  }
  if (!settings.link) return { ok: false, error: '还没有导入节点' };

  let node;
  try {
    node = parseVlessLink(settings.link);
  } catch (e) {
    setStatus('error', '节点链接有问题：' + e.message);
    return { ok: false, error: e.message };
  }

  const userData = app.getPath('userData');
  fs.mkdirSync(userData, { recursive: true });
  const config = buildConfig(node, settings.mode, 'windows');
  fs.writeFileSync(configPath(), JSON.stringify(config, null, 2), 'utf8');

  const exe = singBoxPath();
  if (!fs.existsSync(exe)) {
    const msg = '找不到 sing-box.exe（' + exe + '），安装包可能不完整';
    setStatus('error', msg);
    return { ok: false, error: msg };
  }

  logTail = [];
  stoppingCore = false;
  setStatus(status === 'reconnecting' ? 'reconnecting' : 'connecting', '');
  writeLog('app', '启动 sing-box（模式 ' + settings.mode + '）');

  let child;
  try {
    child = spawn(exe, ['run', '-c', configPath()], {
      cwd: userData, // cache.db / rule-set 缓存落在可写的 userData
      windowsHide: true,
    });
  } catch (e) {
    setStatus('error', '启动 sing-box 失败：' + e.message);
    return { ok: false, error: e.message };
  }
  core = child;

  coreExitPromise = new Promise((resolve) => {
    child.once('exit', (code, signal) => resolve({ code, signal }));
  });

  child.stdout.on('data', appendLog);
  child.stderr.on('data', appendLog);
  child.on('error', (e) => {
    appendLog('spawn error: ' + e.message);
  });
  child.on('exit', (code, signal) => {
    if (connectedTimer) {
      clearTimeout(connectedTimer);
      connectedTimer = null;
    }
    if (core === child) core = null;
    writeLog(
      'app',
      'sing-box 退出（代码 ' + (code === null ? signal : code) +
        (stoppingCore ? '，主动停止' : '，意外退出') + '）'
    );
    if (stoppingCore || quitting) {
      // 主动停止：状态由 stopCore 收尾，这里不抢
      return;
    }
    connectedSince = null;
    stopHealthChecks();
    if (userWantsOn) {
      // 意外退出自动拉起（限次退避），不再直接躺平报错
      scheduleAutoRestart('sing-box 意外退出');
    } else {
      setStatus('error', 'sing-box 异常退出（代码 ' + (code === null ? signal : code) + '），日志见下方');
    }
  });

  // 兜底：日志里没匹配到 started 时，进程活过 10 秒也视为已连接
  //（首次运行要经代理下载 geoip/geosite 规则集，可能稍慢）。
  // 连上后健康检查会在 6 秒内验证是否真的通，不通会自动重启。
  connectedTimer = setTimeout(markConnected, 10000);

  return { ok: true };
}

function waitExit(promise, ms) {
  return Promise.race([
    promise.then(() => true),
    new Promise((resolve) => setTimeout(() => resolve(false), ms)),
  ]);
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

// 主动停止核心并确保进程树与 TUN 路由清理干净。
// opts.reconnecting=true 时结束状态保持“重连中”而不是“未连接”。
async function stopCore(opts) {
  const reconnecting = Boolean(opts && opts.reconnecting);
  stopHealthChecks();
  if (restartTimer) {
    clearTimeout(restartTimer);
    restartTimer = null;
  }
  if (!core) {
    connectedSince = null;
    if (!quitting) setStatus(reconnecting ? 'reconnecting' : 'idle', reconnecting ? lastError : '');
    return;
  }
  stoppingCore = true;
  if (!reconnecting) setStatus('stopping', '');
  const child = core;
  const exitPromise = coreExitPromise;
  try {
    child.kill();
  } catch (e) {
    /* 已退出 */
  }
  let exited = await waitExit(exitPromise, 3000);
  if (!exited && IS_WINDOWS && child.pid) {
    // 兜底强杀整棵进程树。WinTun 网卡和它上面的路由随进程退出由系统回收。
    writeLog('app', 'sing-box 3 秒未退出，taskkill 进程树');
    await new Promise((resolve) => {
      execFile(
        'taskkill',
        ['/PID', String(child.pid), '/T', '/F'],
        { windowsHide: true },
        () => resolve()
      );
    });
    exited = await waitExit(exitPromise, 3000);
  }
  if (!exited && child.pid) {
    // 最后一手：SIGKILL（Windows 上等价于 TerminateProcess）
    try { child.kill('SIGKILL'); } catch (e) { /* ignore */ }
    await waitExit(exitPromise, 2000);
  }
  if (core === child) core = null;
  stoppingCore = false;
  connectedSince = null;
  // 给系统一点时间回收 TUN 网卡/路由再拉起，避免新核心抢路由失败
  if (reconnecting) await sleep(600);
  if (!quitting) setStatus(reconnecting ? 'reconnecting' : 'idle', reconnecting ? lastError : '');
}

// 自动重启：健康检查判定没网、或核心意外退出时走这里。限次 + 退避，
// 超限后停在 error 状态等用户手动处理，不无限循环。
function scheduleAutoRestart(reason) {
  if (!userWantsOn || quitting) return;
  if (restartTimer) return; // 已排队
  if (!restartLimiter.allow()) {
    userWantsOn = false;
    writeLog('app', '自动重启次数超限（10 分钟内 5 次），停止自愈：' + reason);
    setStatus('error', '连接反复中断，自动重连已暂停。请检查网络后手动重新开启，日志在下方。');
    return;
  }
  const attempt = restartLimiter.count();
  const delay = restartDelayMs(attempt);
  restartLimiter.record();
  autoRestartCount++;
  writeLog('app', '自动重连（' + reason + '），' + delay + 'ms 后重启核心，第 ' + autoRestartCount + ' 次');
  setStatus('reconnecting', '');
  restartTimer = setTimeout(() => {
    restartTimer = null;
    coreOp(async () => {
      if (!userWantsOn || quitting) return;
      await stopCore({ reconnecting: true });
      if (!userWantsOn || quitting) return;
      const r = startCore();
      if (!r.ok) {
        writeLog('app', '自动重连启动失败：' + (r.error || ''));
        scheduleAutoRestart('启动失败');
      }
    });
  }, delay);
}

// 用户手动操作（开关/换模式/换节点）触发的重启：清掉自愈计数，立即执行。
async function restartCoreManual() {
  restartLimiter.reset();
  health.reset();
  await stopCore({ reconnecting: Boolean(core) });
  if (core) return { ok: true };
  return startCore();
}

// ---------------------------------------------------------- 健康检查
function startHealthChecks() {
  stopHealthChecks();
  healthFirstTimer = setTimeout(() => {
    healthFirstTimer = null;
    probeHealth();
  }, HEALTH_FIRST_DELAY_MS);
  healthTimer = setInterval(probeHealth, HEALTH_INTERVAL_MS);
}

function stopHealthChecks() {
  if (healthTimer) {
    clearInterval(healthTimer);
    healthTimer = null;
  }
  if (healthFirstTimer) {
    clearTimeout(healthFirstTimer);
    healthFirstTimer = null;
  }
}

// 经代理 HTTP 探测：返回 { ok, ms }。TUN 开启时请求必然进 TUN 走代理
// （gstatic 不命中国内直连规则；全局模式更不用说）。
function probeProxyHttp() {
  return new Promise((resolve) => {
    const startedAt = Date.now();
    let settled = false;
    const done = (ok) => {
      if (settled) return;
      settled = true;
      resolve({ ok, ms: Date.now() - startedAt });
    };
    let req;
    try {
      req = https.get(
        HEALTH_URL,
        { headers: { 'User-Agent': 'XiaomanProxy/' + VERSION } },
        (res) => {
          res.resume();
          res.on('end', () => done(res.statusCode >= 200 && res.statusCode < 400));
          res.on('error', () => done(false));
        }
      );
    } catch (e) {
      return done(false);
    }
    req.setTimeout(HEALTH_TIMEOUT_MS, () => {
      req.destroy(new Error('timeout'));
    });
    req.on('error', () => done(false));
  });
}

async function probeHealth() {
  if (healthProbing || quitting) return;
  if (status !== 'connected' || !core) return;
  if (speedTest) return; // 测速占满带宽时探测容易误报，跳过这一轮
  healthProbing = true;
  try {
    const { ok, ms } = await probeProxyHttp();
    if (status !== 'connected' || !core) return; // 探测期间状态已变
    recordProxyLatency(ok ? ms : null);
    const result = health.record(ok);
    if (ok) {
      writeLog('health', '探测正常，代理延迟 ' + ms + 'ms');
    } else {
      writeLog(
        'health',
        '探测失败（连续 ' + result.consecutiveFails + '/' + HEALTH_FAIL_THRESHOLD + '）'
      );
    }
    pushState();
    if (result.action === 'restart') {
      health.reset();
      scheduleAutoRestart('健康检查连续 ' + HEALTH_FAIL_THRESHOLD + ' 次失败');
    }
  } finally {
    healthProbing = false;
  }
}

// -------------------------------------------------------------- 延迟
function recordProxyLatency(ms) {
  latency.proxy = ms;
  latency.proxyHistory.push(ms);
  if (latency.proxyHistory.length > LATENCY_HISTORY_MAX) latency.proxyHistory.shift();
  latency.updatedAt = Date.now();
}

function recordTcpLatency(ms) {
  latency.tcp = ms;
  latency.tcpHistory.push(ms);
  if (latency.tcpHistory.length > LATENCY_HISTORY_MAX) latency.tcpHistory.shift();
  latency.updatedAt = Date.now();
}

// TCP 直连节点计时。节点是域名时先解析（缓存 IP，代理挂了 DNS 被劫持
// 解析失败时还能用缓存测）；TUN 开启时靠服务器直连规则绕开代理。
function probeTcpLatency() {
  if (latencyProbing || !settings.link || quitting) return Promise.resolve(null);
  let node;
  try {
    node = parseVlessLink(settings.link);
  } catch (e) {
    return Promise.resolve(null);
  }
  latencyProbing = true;
  const finish = (ms) => {
    latencyProbing = false;
    recordTcpLatency(ms);
    pushState();
    return ms;
  };
  const connectTo = (host) =>
    new Promise((resolve) => {
      const startedAt = Date.now();
      let settled = false;
      const done = (ms) => {
        if (settled) return;
        settled = true;
        resolve(ms);
      };
      const socket = net.connect({ host, port: node.port });
      socket.setTimeout(LATENCY_TIMEOUT_MS);
      socket.once('connect', () => {
        const ms = Date.now() - startedAt;
        socket.destroy();
        done(ms);
      });
      socket.once('timeout', () => {
        socket.destroy();
        done(null);
      });
      socket.once('error', () => {
        socket.destroy();
        done(null);
      });
    });

  const isIp = net.isIP(node.server) !== 0;
  if (isIp) {
    lastResolvedServerIp = node.server;
    return connectTo(node.server).then(finish);
  }
  return new Promise((resolve) => {
    dns.lookup(node.server, { family: 4 }, (err, address) => {
      if (!err && address) {
        lastResolvedServerIp = address;
        resolve(connectTo(address));
      } else if (lastResolvedServerIp) {
        resolve(connectTo(lastResolvedServerIp));
      } else {
        resolve(null);
      }
    });
  }).then(finish);
}

function startLatencyTimer() {
  stopLatencyTimer();
  if (!settings.link) return;
  probeTcpLatency();
  latencyTimer = setInterval(probeTcpLatency, LATENCY_INTERVAL_MS);
}

function stopLatencyTimer() {
  if (latencyTimer) {
    clearInterval(latencyTimer);
    latencyTimer = null;
  }
}

// -------------------------------------------------------------- 测速
function pushSpeedProgress(payload) {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send('speedtest-progress', payload);
  }
}

function speedDownload(session) {
  return new Promise((resolve) => {
    const meter = new SpeedMeter(2000);
    let lastPush = 0;
    const url =
      'https://speed.cloudflare.com/__down?bytes=' + SPEED_DOWN_BYTES;
    const startedAt = Date.now();
    let req;
    const finish = (ok, error) => {
      resolve({
        ok,
        error: error || '',
        bps: meter.averageBps(),
        bytes: meter.totalBytes,
        elapsedMs: Date.now() - startedAt,
      });
    };
    const doGet = (target, redirects) => {
      req = https.get(
        target,
        { headers: { 'User-Agent': 'XiaomanProxy/' + VERSION } },
        (res) => {
          if (
            res.statusCode >= 300 &&
            res.statusCode < 400 &&
            res.headers.location &&
            redirects < 3
          ) {
            res.resume();
            doGet(res.headers.location, redirects + 1);
            return;
          }
          if (res.statusCode !== 200) {
            res.resume();
            finish(false, '测速服务器返回 ' + res.statusCode);
            return;
          }
          res.on('data', (chunk) => {
            meter.add(chunk.length);
            const now = Date.now();
            if (now - lastPush >= 200) {
              lastPush = now;
              pushSpeedProgress({
                phase: 'down',
                bps: meter.rateBps(now),
                avgBps: meter.averageBps(now),
                bytes: meter.totalBytes,
                totalBytes: SPEED_DOWN_BYTES,
                elapsedMs: now - startedAt,
              });
            }
          });
          res.on('end', () => finish(true));
          res.on('error', (e) => finish(false, e.message));
        }
      );
      session.req = req;
      req.setTimeout(SPEED_TIMEOUT_MS, () => req.destroy(new Error('测速超时')));
      req.on('error', (e) => {
        if (session.cancelled) finish(false, '已取消');
        else finish(false, e.message);
      });
    };
    doGet(url, 0);
  });
}

function speedUpload(session) {
  return new Promise((resolve) => {
    const meter = new SpeedMeter(2000);
    const startedAt = Date.now();
    let lastPush = 0;
    let finished = false;
    const finish = (ok, error) => {
      if (finished) return;
      finished = true;
      resolve({
        ok,
        error: error || '',
        bps: meter.averageBps(),
        bytes: meter.totalBytes,
        elapsedMs: Date.now() - startedAt,
      });
    };
    const req = https.request(
      'https://speed.cloudflare.com/__up',
      {
        method: 'POST',
        headers: {
          'User-Agent': 'XiaomanProxy/' + VERSION,
          'Content-Type': 'application/octet-stream',
          'Content-Length': SPEED_UP_BYTES,
        },
      },
      (res) => {
        res.resume();
        res.on('end', () => finish(res.statusCode >= 200 && res.statusCode < 400,
          res.statusCode >= 400 ? '测速服务器返回 ' + res.statusCode : ''));
        res.on('error', (e) => finish(false, e.message));
      }
    );
    session.req = req;
    req.setTimeout(SPEED_TIMEOUT_MS, () => req.destroy(new Error('测速超时')));
    req.on('error', (e) => finish(false, session.cancelled ? '已取消' : e.message));

    const chunk = Buffer.alloc(256 * 1024, 0x61);
    let sent = 0;
    const writeMore = () => {
      if (session.cancelled || finished) return;
      while (sent < SPEED_UP_BYTES) {
        const n = Math.min(chunk.length, SPEED_UP_BYTES - sent);
        sent += n;
        const canContinue = req.write(n === chunk.length ? chunk : chunk.subarray(0, n), () => {
          meter.add(n);
          const now = Date.now();
          if (now - lastPush >= 200) {
            lastPush = now;
            pushSpeedProgress({
              phase: 'up',
              bps: meter.rateBps(now),
              avgBps: meter.averageBps(now),
              bytes: meter.totalBytes,
              totalBytes: SPEED_UP_BYTES,
              elapsedMs: now - startedAt,
            });
          }
        });
        if (!canContinue) {
          req.once('drain', writeMore);
          return;
        }
      }
      req.end();
    };
    writeMore();
  });
}

async function runSpeedTest() {
  if (speedTest) return { ok: false, error: '测速正在进行' };
  if (status !== 'connected' || !core) {
    return { ok: false, error: '请先开启连接再测速（测的是经代理的速度）' };
  }
  const session = { cancelled: false, req: null, phase: 'down' };
  speedTest = session;
  pushState();
  writeLog('speed', '开始测速（下载 ' + SPEED_DOWN_BYTES + ' 字节 + 上传 ' + SPEED_UP_BYTES + ' 字节）');
  try {
    const down = await speedDownload(session);
    if (session.cancelled) throw new Error('已取消');
    if (!down.ok) throw new Error('下载测速失败：' + down.error);
    session.phase = 'up';
    pushState();
    pushSpeedProgress({ phase: 'up', bps: 0, bytes: 0, totalBytes: SPEED_UP_BYTES, downBps: down.bps });
    const up = await speedUpload(session);
    if (session.cancelled) throw new Error('已取消');
    if (!up.ok) {
      // 上传端点可能被 Cloudflare 风控拦截（403）：保留下载结果，单独标注
      lastSpeedResult = {
        downBps: down.bps,
        upBps: null,
        at: Date.now(),
        cancelled: false,
        error: '上传测速失败：' + up.error,
      };
      writeLog('speed', '下载 ' + (down.bps / 125000).toFixed(1) + ' Mbps；' + lastSpeedResult.error);
      pushSpeedProgress({ phase: 'done', downBps: down.bps, upBps: null, error: lastSpeedResult.error });
      return { ok: true, result: lastSpeedResult };
    }
    lastSpeedResult = { downBps: down.bps, upBps: up.bps, at: Date.now(), cancelled: false };
    writeLog(
      'speed',
      '测速完成：下载 ' + (down.bps / 125000).toFixed(1) + ' Mbps，上传 ' +
        (up.bps / 125000).toFixed(1) + ' Mbps'
    );
    pushSpeedProgress({ phase: 'done', downBps: down.bps, upBps: up.bps });
    return { ok: true, result: lastSpeedResult };
  } catch (e) {
    const cancelled = session.cancelled || e.message === '已取消';
    lastSpeedResult = {
      downBps: lastSpeedResult ? lastSpeedResult.downBps : null,
      upBps: lastSpeedResult ? lastSpeedResult.upBps : null,
      at: Date.now(),
      cancelled,
      error: cancelled ? '' : e.message,
    };
    writeLog('speed', cancelled ? '测速已取消' : '测速失败：' + e.message);
    pushSpeedProgress({ phase: cancelled ? 'cancelled' : 'error', error: e.message });
    return { ok: false, error: e.message, cancelled };
  } finally {
    speedTest = null;
    pushState();
  }
}

function cancelSpeedTest() {
  if (!speedTest) return;
  speedTest.cancelled = true;
  if (speedTest.req) {
    try { speedTest.req.destroy(new Error('已取消')); } catch (e) { /* ignore */ }
  }
}

// ---------------------------------------------------------------- IPC
ipcMain.handle('get-state', () => publicState());

ipcMain.handle('import-link', async (_event, link) => {
  let node;
  try {
    node = parseVlessLink(typeof link === 'string' ? link : '');
  } catch (e) {
    return { ok: false, error: e.message, state: publicState() };
  }
  const wasRunning = Boolean(core);
  settings.link = link.trim();
  saveSettings();
  refreshNodeName();
  lastResolvedServerIp = null;
  latency.tcpHistory = [];
  latency.proxyHistory = [];
  writeLog('app', '已导入节点：' + node.name);
  startLatencyTimer();
  if (wasRunning) {
    // 换了节点：重启核心让新节点生效
    const r = await coreOp(restartCoreManual);
    return { ok: r.ok, error: r.error || '', state: publicState() };
  }
  if (status === 'error') setStatus('idle', '');
  pushState();
  return { ok: true, error: '', state: publicState() };
});

ipcMain.handle('clear-node', async () => {
  userWantsOn = false;
  cancelSpeedTest();
  await coreOp(() => stopCore());
  settings.link = null;
  saveSettings();
  refreshNodeName();
  stopLatencyTimer();
  latency.tcp = null;
  latency.proxy = null;
  latency.tcpHistory = [];
  latency.proxyHistory = [];
  writeLog('app', '已清除节点');
  setStatus('idle', '');
  return { ok: true, state: publicState() };
});

ipcMain.handle('set-mode', async (_event, mode) => {
  settings.mode = mode === 'global' ? 'global' : 'rule';
  saveSettings();
  writeLog('app', '切换模式：' + settings.mode);
  if (core) {
    const r = await coreOp(restartCoreManual);
    return { ok: r.ok, error: r.error || '', state: publicState() };
  }
  pushState();
  return { ok: true, state: publicState() };
});

ipcMain.handle('set-power', async (_event, on) => {
  if (on) {
    userWantsOn = true;
    restartLimiter.reset();
    health.reset();
    const r = await coreOp(async () => startCore());
    if (!r.ok) userWantsOn = false;
    return { ok: r.ok, error: r.error || '', state: publicState() };
  }
  userWantsOn = false;
  cancelSpeedTest();
  await coreOp(() => stopCore());
  writeLog('app', '用户断开连接');
  return { ok: true, state: publicState() };
});

ipcMain.handle('probe-latency', async () => {
  const tcp = await probeTcpLatency();
  let proxy = null;
  if (status === 'connected' && core && !speedTest) {
    const r = await probeProxyHttp();
    proxy = r.ok ? r.ms : null;
    recordProxyLatency(proxy);
    health.record(r.ok);
    pushState();
  }
  return { ok: true, tcp, proxy, state: publicState() };
});

ipcMain.handle('speedtest-start', async () => {
  const r = await runSpeedTest();
  return { ...r, state: publicState() };
});

ipcMain.handle('speedtest-cancel', () => {
  cancelSpeedTest();
  return { ok: true, state: publicState() };
});

ipcMain.handle('get-logs', () => { flushLog(); return { ok: true, text: readLogTail(65536) }; });

ipcMain.handle('open-log-dir', async () => {
  try {
    fs.mkdirSync(logsDir(), { recursive: true });
    const err = await shell.openPath(logsDir());
    return { ok: !err, error: err || '' };
  } catch (e) {
    return { ok: false, error: e.message };
  }
});

// ------------------------------------------------------------ 窗口/托盘
function createWindow() {
  mainWindow = new BrowserWindow({
    width: 440,
    height: 800,
    minWidth: 380,
    minHeight: 620,
    title: '小满专线',
    icon: iconPath(),
    autoHideMenuBar: true,
    backgroundColor: '#101110',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });
  mainWindow.loadFile(path.join(__dirname, 'renderer', 'index.html'));

  mainWindow.on('close', (event) => {
    // 有托盘时关窗口只是收进托盘，代理保持运行；从托盘菜单“退出”才真退出。
    if (!quitting && tray) {
      event.preventDefault();
      mainWindow.hide();
    }
  });
  mainWindow.on('closed', () => {
    mainWindow = null;
  });
}

function showWindow() {
  if (!mainWindow) {
    createWindow();
    return;
  }
  if (mainWindow.isMinimized()) mainWindow.restore();
  mainWindow.show();
  mainWindow.focus();
}

const STATUS_TEXT = {
  idle: '未连接',
  connecting: '连接中…',
  connected: '已连接',
  reconnecting: '重连中…',
  stopping: '断开中…',
  error: '出错',
};

function updateTrayMenu() {
  if (!tray) return;
  const running = userWantsOn || status === 'connected' || status === 'connecting' || status === 'reconnecting';
  const statusText = STATUS_TEXT[status] || status;
  tray.setToolTip('小满专线 · ' + statusText);
  tray.setContextMenu(
    Menu.buildFromTemplate([
      { label: '小满专线（' + statusText + '）', enabled: false },
      { type: 'separator' },
      { label: '打开窗口', click: showWindow },
      {
        label: running ? '断开连接' : '开启连接',
        enabled: Boolean(settings.link) && status !== 'stopping',
        click: async () => {
          if (running) {
            userWantsOn = false;
            cancelSpeedTest();
            await coreOp(() => stopCore());
          } else {
            userWantsOn = true;
            restartLimiter.reset();
            health.reset();
            const r = await coreOp(async () => startCore());
            if (!r.ok) userWantsOn = false;
          }
        },
      },
      { type: 'separator' },
      {
        label: '退出',
        click: () => {
          quitting = true;
          app.quit();
        },
      },
    ])
  );
}

function createTray() {
  try {
    const image = nativeImage.createFromPath(iconPath());
    tray = new Tray(image.isEmpty() ? nativeImage.createEmpty() : image.resize({ width: 32, height: 32 }));
    tray.on('click', showWindow);
    tray.on('double-click', showWindow);
    updateTrayMenu();
  } catch (e) {
    tray = null; // 托盘失败不影响主功能，关窗口即退出
  }
}

// ---------------------------------------------------------------- 启动
const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', showWindow);

  app.whenReady().then(async () => {
    pruneLogs();
    loadSettings();
    writeLog('app', '小满专线 Windows 端启动，版本 ' + VERSION);
    createWindow();
    createTray();
    pushState();
    startLatencyTimer();
    // 休眠唤醒后连接最容易半开：立刻探测一轮，失败计数交给健康状态机，
    // 再补一轮 6 秒后的探测加速判定。
    powerMonitor.on('resume', () => {
      writeLog('app', '系统从休眠唤醒');
      probeTcpLatency();
      if (status === 'connected' && core) {
        probeHealth();
        setTimeout(probeHealth, 6000);
      }
    });
    await ensureAdmin();
    pushState();
  });

  app.on('window-all-closed', () => {
    if (!tray) app.quit();
  });

  app.on('before-quit', (event) => {
    quitting = true;
    userWantsOn = false;
    cancelSpeedTest();
    stopHealthChecks();
    stopLatencyTimer();
    if (core && !quitCleanupDone) {
      event.preventDefault();
      coreOp(() => stopCore()).finally(() => {
        quitCleanupDone = true;
        writeLog('app', '退出，核心已停止');
        flushLog();
        app.quit();
      });
    }
  });

  // 兜底：进程被强杀/异常退出时尽量带走 sing-box
  process.on('exit', () => {
    if (core) {
      try {
        core.kill();
      } catch (e) {
        /* ignore */
      }
    }
  });
}
