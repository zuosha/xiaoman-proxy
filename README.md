# 小满专线

自用代理客户端，只连自己的一台 VLESS + Reality 服务器，一键开关。安卓 + Windows 两端，基于开源 sing-box 内核。

## 产出

- 安卓：`~/workspace/your_files/xiaoman-proxy.apk`（约 27MB，arm64-v8a，debug 签名可侧载）
- Windows：`~/workspace/your_files/xiaoman-proxy-windows.zip`（约 168MiB，解压即用，免安装）

## 首次使用

1. 在服务器上重新生成一条新的 vless:// 链接（旧链接若曾截图外发，务必换新）。
2. 安卓：安装 APK → 打开「小满专线」→ 粘贴链接导入 → 点大按钮 → 同意 VPN 授权。
3. Windows：解压 zip → 双击 `小满专线/小满专线.exe` → 同意以管理员重启（TUN 需要）→ 粘贴链接导入 → 点大按钮。
4. 模式：**规则** = 国内网站/IP 直连、其余走代理（首次开启要经代理下载 geoip/geosite 规则集，稍等）；**全局** = 全部走代理（局域网除外）。

节点参数不写死在安装包里：链接只保存在本机（安卓 SharedPreferences / Windows `%APPDATA%\小满专线\settings.json`），界面里有「重新导入」「清除节点」。

## 实现方式

- 共享逻辑 `shared/config.js`：解析 vless:// 链接（只接受 security=reality）、生成 sing-box 配置（tun 入站全流量、vless+utls+reality 出站、DNS 远程 DoH 经代理 + 国内域名本地解析、规则模式 geoip-cn/geosite-cn 远程 rule-set 直连）。安卓端有等价 Java 实现 `android/src/com/xiaoman/proxy/NodeConfig.java`，输出已与 JS 版做 JSON 语义对比一致。改配置逻辑记得两边同步。
- 安卓（`android/`）：纯 Java 界面 + libbox（sing-box 的 gomobile 绑定）+ VpnService 全流量 VPN，前台服务 specialUse 类型，通知栏常驻带关闭动作。手动打包（aapt2+javac+d8+zipalign+apksigner，无 Gradle），`android/build.sh` 一键出包，`android/test.sh` 跑单元测试。
- Windows（`windows/`）：Electron 界面 + 官方 sing-box.exe 子进程，TUN 全流量（内置 WinTun），启动自动检测管理员并提权重启，关窗口收进系统托盘保持连接。`windows/build.sh` 一键打包（Linux 交叉打包 win32-x64 便携 zip）。

## 内核版本与许可证

- sing-box 官方 v1.14.12（Windows exe / Linux 校验用）；安卓 libbox 1.14.10（JitPack `com.github.singbox-android:libbox` 的 aar，官方 release 不提供 aar）。
- sing-box 是 GPL-3.0-or-later：许可证全文见 `licenses/GPL-3.0.txt`，sing-box 版权声明见 `licenses/sing-box-LICENSE.txt`（Windows 包内也附带）。本项目源码即对应源代码，自用分发时请连同源码与许可证一起给。
- geoip/geosite rule-set 来自 SagerNet/sing-geoip、SagerNet/sing-geosite，运行时经代理下载并缓存。

## v2.0（安卓端迭代）

针对“有时没网、断开重连又好”：TUN MTU 9000→1400（移动网 PMTU 黑洞）、去掉 TUN IPv6 地址 + DNS `ipv4_only`（无 v6 出口时连接挂起）、远程 DNS 由 DoH 改 UDP 8.8.8.8 经代理（DoH 长连接是单点故障）+ `store_dns` 缓存、服务器 IP/域名直连规则防回环、rule-set 7 天自动更新、出站 `connect_timeout`/`tcp_keep_alive`。配置修复已同步 `shared/config.js`、`windows/shared/config.js` 与安卓 `NodeConfig.java`（Windows 界面未动，下次打包自动带上）。
安卓新增自愈：每 30 秒经代理探测 `generate_204`，连续 3 次失败自动重启内核（2 分钟冷却），WiFi↔5G 切换自动重连，界面显示健康状态并引导加电池白名单；日志落盘应用私有目录 `files/logs/`（app.log + sing-box.log），界面可查看/复制。
界面按展示馆设计系统推倒重做（近黑底+哑光金铜、玻璃卡、呼吸光晕大开关），新增节点延迟（TCP+经代理 HTTP、等级色标、历史曲线）与一键网速测试（Cloudflare 下载 25MB/上传 10MB，约占用 35MB 流量，可取消）。

## 验证情况

- `node test/config.test.js`（设 `SING_BOX` 环境变量指向 Linux 版 sing-box）：10 项全过，含 rule/global × android/windows 四种配置的 `sing-box check`。
- 安卓 `test.sh` 配置+核心逻辑断言全过（v2 含健康检查状态机/延迟等级），生成配置过 `sing-box check` 且与 JS 版一致；APK 构建、签名、zipalign、badging 检查通过。
- Windows `node --check` 全过，假参数配置过 `sing-box check`，zip 完整性与内容核查通过。
- 真机连通性未验证（无真机/无真实链接测试）：VPN 授权与首次连接、规则集首次下载、切网重连、Windows UAC 提权与 TUN 路由/DNS 恢复、杀软/SmartScreen 提示，均待实测。

## 已知限制

- 安卓仅 arm64-v8a；debug 签名（侧载没问题，上架需另行申报）；国产 ROM 可能杀前台服务，需加电池白名单。
- Windows 包体积大（Electron 45 本体 + sing-box.exe）；未做代码签名，SmartScreen 需点「仍要运行」；exe 图标为 Electron 默认（Linux 交叉打包嵌图标需 Wine）；关代理靠终止 sing-box 进程，路由恢复待真机确认。
- 本机保存的链接/配置为明文（运行必需），不要把数据目录外发。
