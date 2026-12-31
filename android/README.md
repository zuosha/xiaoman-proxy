# 小满专线 · 安卓端

自用代理客户端，只连用户自建的一台 VLESS+Reality 服务器，一键开关。
核心是 sing-box 的 libbox（`../third-party/libbox-1.14.10.aar`），界面与平台层为纯 Java 手写。

## 构建

```bash
./build.sh   # 输出 ~/workspace/your_files/xiaoman-proxy.apk
./test.sh    # NodeConfig JVM 单元测试 + 官方 sing-box check（若二进制存在）
```

- 无 Gradle：aapt2 + javac + d8 + zipalign + apksigner 手动打包。
- **只打 arm64-v8a**（用户手机为 arm64 安卓机），APK 约 27MB；
  `libbox.so` 未压缩 82MB，压缩存放在 APK 内（`extractNativeLibs=true`，安装时解压）。
  如需给 32 位或 x86 设备用，改 build.sh 里取 .so 的 ABI 并在 manifest/打包中加对应目录。
- debug 签名 keystore 在本目录 `debug.keystore` 持久保存，保证可覆盖安装升级，别删。
- minSdk 26，targetSdk 35，包名 `com.xiaoman.proxy`，应用名「小满专线」。

## 结构

- `src/com/xiaoman/proxy/NodeConfig.java` — vless:// 解析 + sing-box 配置生成，
  与 `../shared/config.js` 等价（改一处同步另一处），无 Android/org.json 依赖。
- `src/com/xiaoman/proxy/MainActivity.java` — 极简中文界面（导入、大开关、规则/全局切换）。
- `src/com/xiaoman/proxy/ProxyVpnService.java` — VpnService 前台服务，
  实现 libbox 的 PlatformInterface / CommandServerHandler（参考官方 SFA 思路的简化版）。
- `src/com/xiaoman/proxy/Iterators.java` — libbox 迭代器接口的 List 实现。
- `test/` — 纯 JVM 单元测试（假参数）。

## 说明

- 节点链接只存本机 SharedPreferences，代码里不硬编码任何服务器参数。
- 前台服务类型用 `specialUse`（已声明 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 与
  `FOREGROUND_SERVICE_SPECIAL_USE` 权限），满足 targetSdk 35 / Android 14+ 要求；
  自用侧载没问题，若上架 Play 需另行申报。
- 规则模式首次连接会经代理下载 geoip-cn / geosite-cn rule-set，稍慢属正常，
  之后走 cache_file 缓存。
- `localDNSTransport` 返回 null，DNS 走配置里的 remote（8.8.8.8 UDP 经代理，v2 由 DoH 改来）/ local 服务器。
- v2：健康检查自愈（30s 探测、连败 3 次重启内核、切网重连）、日志落盘 `files/logs/`、延迟/网速卡片、展示馆设计系统 UI（`UiViews.java`）。
- TUN 全量路由（0.0.0.0/0 + ::/0）进 sing-box，私网与国内直连由路由规则处理。
