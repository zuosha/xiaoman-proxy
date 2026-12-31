# 小满专线 · Windows 端

自用代理客户端：只连自建的一台 VLESS+Reality 服务器，一键开关。
Electron 界面 + 官方 sing-box（TUN 模式，内置 WinTun）。

## 使用

1. 解压 `xiaoman-proxy-windows.zip` 到任意目录（不要放需要特殊权限的目录也可以，
   程序数据写在 `%APPDATA%\小满专线\`，不在解压目录）。
2. 双击 `小满专线.exe`。TUN 需要管理员权限，程序会弹窗并尝试以管理员身份重启自身，
   在系统 UAC 弹窗里点“是”。
3. 首次打开粘贴服务器生成的 `vless://` 链接导入，之后点大开关即可。
   链接只保存在本机 `%APPDATA%\小满专线\settings.json`，包里不含任何节点参数。
4. 规则模式 = 国内直连、国外走代理；全局模式 = 除局域网外全部走代理。
   已连接时切换模式会自动重启核心生效。
5. 关闭窗口只是收进系统托盘（代理保持运行），右键托盘图标选“退出”才真正退出
   并断开连接、恢复路由。
6. 界面有延迟卡（节点直连 TCP 延迟 + 经代理延迟，带历史曲线）和测速卡
   （经代理到 Cloudflare 端点测下载/上传，约占用 35 MB 流量，可取消）。

## 第二版（0.2.0）：稳定性与自愈

- 健康检查：连接后每 30 秒经代理探测 `https://www.gstatic.com/generate_204`
  （超时 5 秒），连续 3 次失败判定“连着但没网”（半开连接/NAT 失效/切网/
  休眠唤醒），自动重启 sing-box 核心，界面显示“重连中”。
- sing-box 意外退出自动拉起，指数退避（1s→30s 封顶），10 分钟内最多 5 次，
  超限停在出错状态等手动处理，不无限循环。
- 系统休眠唤醒后立即探测一轮，加速发现半开连接。
- 日志落盘：`%APPDATA%\小满专线\logs\app-YYYYMMDD.log`，按天分文件保留
  7 天，界面右上角日志按钮可查看/打开文件夹。日志含访问域名，不要外发。
- 停止/退出时确保进程树被清理（kill → taskkill /T /F → SIGKILL），
  重启前留 600ms 给系统回收 TUN 网卡与路由。
- 配置层修复（共享逻辑 `../shared/config.js`）：TUN MTU 9000→1400、
  去掉 IPv6 地址 + DNS `ipv4_only`、远程 DNS 改 UDP 经代理（原 DoH 长连接
  是“没网”主因之一）+ DNS 缓存落盘、服务器 IP 直连规则防回环、
  rule-set `update_interval`、出站 `connect_timeout`/`tcp_keep_alive`。
- UI 按《UI 展示馆》设计系统推倒重做：暖近黑底 + 哑光金铜唯一强调色、
  玻璃卡、漂移光晕 + 细噪点、大开关呼吸光晕/状态动效、数字滚动插值。

## 目录

- `main.js` — 主进程：管理员检测/提权、sing-box 子进程管理、健康检查自愈、
  延迟探测、网速测试、日志落盘、托盘、IPC
- `lib/logic.js` — 纯逻辑（延迟等级/健康状态机/重启限流/测速计算），
  主进程与渲染进程共用，`npm test` 跑单元测试
- `preload.js` — contextBridge 接口（渲染进程拿不到节点链接本身）
- `renderer/` — 单页中文界面
- `scripts/sync-shared.js` — 把 `../shared/config.js` 同步到 `shared/config.js`
  （共享逻辑只有一份真源，不要直接改 `windows/shared/` 里的副本）
- `scripts/make-icon.js` — 纯 Node 自绘图标，生成 `assets/icon.png` / `icon.ico`
- `build.sh` — Linux 上交叉打包 Windows 便携包（无 Wine，不做 NSIS 安装包）

## 构建

```bash
cd windows
npm install   # 首次
bash build.sh # 产物 ~/workspace/your_files/xiaoman-proxy-windows.zip
```

构建做的事：同步 shared 逻辑 → 生成图标 → 从
`../third-party/sing-box-windows.zip` 解出 `sing-box.exe` + `libcronet.dll`，
连同 `../licenses/sing-box-LICENSE.txt` 作为 extraResource 放进包的
`resources/` → `@electron/packager --platform=win32 --arch=x64` → zip。

包体积主要来自 Electron 45 本体（主 exe 就约 240MB）+ sing-box.exe（74MB），
已删掉用不上的 Chromium 语言包，zip 后仍约 170MB，属正常。

已知限制：

- 在 Linux 上交叉打包时无法给 exe 嵌图标/版本信息（需要 Wine + rcedit），
  `小满专线.exe` 文件图标是 Electron 默认图标；窗口和托盘图标是自绘的，
  `icon.ico` 也在包内 `resources/` 里，有 Windows/Wine 环境时可再嵌。
- 未做代码签名，首次运行可能被 Windows SmartScreen / 杀毒软件拦截，
  需要手动“仍要运行”/加白名单。
- 管理员提权、TUN 网卡创建、路由与 DNS 恢复需在真机验证。

## 许可

界面代码自用。sing-box 为 GPL-3.0，许可文本随包放在
`resources/sing-box-LICENSE.txt`。
