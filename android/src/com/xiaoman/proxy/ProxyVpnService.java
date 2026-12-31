package com.xiaoman.proxy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.system.OsConstants;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.URL;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.nekohasekai.libbox.BridgeOptions;
import io.nekohasekai.libbox.BridgeSession;
import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.CommandServerHandler;
import io.nekohasekai.libbox.ConnectionOwner;
import io.nekohasekai.libbox.InterfaceUpdateListener;
import io.nekohasekai.libbox.Libbox;
import io.nekohasekai.libbox.LocalDNSTransport;
import io.nekohasekai.libbox.NeighborUpdateListener;
import io.nekohasekai.libbox.NetworkInterface;
import io.nekohasekai.libbox.NetworkInterfaceIterator;
import io.nekohasekai.libbox.OverrideOptions;
import io.nekohasekai.libbox.PlatformInterface;
import io.nekohasekai.libbox.PlatformUser;
import io.nekohasekai.libbox.RoutePrefix;
import io.nekohasekai.libbox.RoutePrefixIterator;
import io.nekohasekai.libbox.SetupOptions;
import io.nekohasekai.libbox.ShellSession;
import io.nekohasekai.libbox.StringIterator;
import io.nekohasekai.libbox.SystemProxyStatus;
import io.nekohasekai.libbox.TunOptions;
import io.nekohasekai.libbox.WIFIState;

/**
 * VPN 前台服务：持有 libbox CommandServer，实现 PlatformInterface / CommandServerHandler。
 * 参考官方 SFA 的思路写的简化版（只连自建一台 Reality 服务器）。
 */
public class ProxyVpnService extends VpnService
        implements PlatformInterface, CommandServerHandler {

    private static final String TAG = "XiaomanProxy";
    private static final String CHANNEL_ID = "vpn";
    private static final int NOTIFICATION_ID = 1;

    public static final String ACTION_START = "com.xiaoman.proxy.START";
    public static final String ACTION_STOP = "com.xiaoman.proxy.STOP";
    public static final String ACTION_RELOAD = "com.xiaoman.proxy.RELOAD";

    public static final int STATUS_STOPPED = 0;
    public static final int STATUS_STARTING = 1;
    public static final int STATUS_STARTED = 2;
    public static final int STATUS_ERROR = 3;

    /** 给 Activity 轮询的静态状态（同进程）。 */
    public static volatile int status = STATUS_STOPPED;
    public static volatile String statusMessage = "";

    // 健康检查状态（给界面展示）
    public static final int HEALTH_OFF = 0;
    public static final int HEALTH_OK = 1;
    public static final int HEALTH_PROBING = 2;      // 探测失败计数中
    public static final int HEALTH_RECONNECTING = 3; // 自动重连中
    public static volatile int healthState = HEALTH_OFF;
    public static volatile String healthMessage = "";
    public static volatile long lastProbeLatencyMs = -1;
    public static volatile int autoReconnectCount = 0;

    private static final long PROBE_INTERVAL_MS = 30_000L;
    private static final long PROBE_FIRST_DELAY_MS = 8_000L;
    private static final int PROBE_TIMEOUT_MS = 5_000;
    private static final String PROBE_URL = "https://www.gstatic.com/generate_204";

    private static volatile boolean libboxSetupDone = false;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();

    private CommandServer commandServer;
    private ParcelFileDescriptor tunFd;
    private boolean stopping;

    private ConnectivityManager connectivity;
    private HandlerThread networkThread;
    private Handler networkHandler;
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile InterfaceUpdateListener interfaceListener;
    private volatile Network defaultNetwork;
    private final HealthMonitor healthMonitor = new HealthMonitor();
    private volatile boolean wantedRunning;
    private volatile boolean healthThreadRunning;
    private volatile long startedAtMs;
    private volatile long lastKernelRestartMs;
    private volatile int networkChangeToken;
    private volatile long lastIntentionalCloseMs;

    // ---------------------------------------------------------------- 生命周期

    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            wantedRunning = false;
            worker.execute(this::stopServiceInternal);
            return START_NOT_STICKY;
        }
        wantedRunning = true;
        // START / RELOAD 都先进前台（startForegroundService 有 5 秒时限）
        startForegroundWithNotification(
                status == STATUS_STARTED ? "已连接" : "连接中…");
        if (ACTION_RELOAD.equals(action)) {
            worker.execute(this::reloadInternal);
        } else {
            worker.execute(this::startInternal);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        worker.execute(this::stopServiceInternal);
        worker.shutdown();
        super.onDestroy();
    }

    @Override
    public void onRevoke() {
        AppLog.w("VPN 被系统撤销");
        wantedRunning = false;
        worker.execute(this::stopServiceInternal);
    }

    // ---------------------------------------------------------------- 启停

    private void startInternal() {
        synchronized (lock) {
            if (status == STATUS_STARTED || status == STATUS_STARTING) {
                // 已在运行则按重载处理（比如重复点开）
                reloadLocked();
                return;
            }
            stopping = false;
            setStatus(STATUS_STARTING, "连接中…");
            updateNotification("连接中…");
            try {
                String config = buildConfigFromPrefs();
                ensureLibboxSetup();
                Libbox.checkConfig(config);
                if (commandServer == null) {
                    commandServer = Libbox.newCommandServer(this, this);
                    commandServer.start();
                }
                commandServer.startOrReloadService(config, new OverrideOptions());
                startedAtMs = System.currentTimeMillis();
                healthMonitor.resetFailures();
                setHealth(HEALTH_OK, "健康检查待首次探测");
                setStatus(STATUS_STARTED, "已连接");
                updateNotification("已连接 · " + currentNodeName() + " · " + currentModeLabel());
                AppLog.i("已连接（" + currentModeLabel() + "）");
                startHealthThread();
            } catch (Exception e) {
                AppLog.e("启动失败", e);
                cleanupAfterFailure();
                setStatus(STATUS_ERROR, "出错：" + friendlyError(e));
            }
        }
    }

    private void reloadInternal() {
        synchronized (lock) {
            if (commandServer == null || status == STATUS_STOPPED) {
                return;
            }
            reloadLocked();
        }
    }

    /** 调用方须持有 lock。 */
    private void reloadLocked() {
        int previous = status;
        setStatus(STATUS_STARTING, "切换中…");
        updateNotification("切换中…");
        try {
            String config = buildConfigFromPrefs();
            Libbox.checkConfig(config);
            commandServer.startOrReloadService(config, new OverrideOptions());
            startedAtMs = System.currentTimeMillis();
            healthMonitor.resetFailures();
            setHealth(HEALTH_OK, "健康检查待首次探测");
            setStatus(STATUS_STARTED, "已连接");
            updateNotification("已连接 · " + currentNodeName() + " · " + currentModeLabel());
            AppLog.i("重载完成（" + currentModeLabel() + "）");
            startHealthThread();
        } catch (Exception e) {
            AppLog.e("重载失败", e);
            if (previous == STATUS_STARTED) {
                // 重载失败时旧服务可能已被拆掉，按出错处理并清理
                cleanupAfterFailure();
            }
            setStatus(STATUS_ERROR, "出错：" + friendlyError(e));
        }
    }

    private void stopServiceInternal() {
        synchronized (lock) {
            if (stopping && status == STATUS_STOPPED) {
                stopSelf();
                return;
            }
            stopping = true;
            try {
                if (commandServer != null) {
                    lastIntentionalCloseMs = System.currentTimeMillis();
                    try {
                        commandServer.closeService();
                    } catch (Exception e) {
                        Log.w(TAG, "closeService 失败", e);
                    }
                    try {
                        commandServer.close();
                    } catch (Exception e) {
                        Log.w(TAG, "commandServer.close 失败", e);
                    }
                    commandServer = null;
                }
            } finally {
                closeTunFd();
                unregisterNetworkCallback();
                setHealth(HEALTH_OFF, "");
                setStatus(STATUS_STOPPED, "未连接");
                AppLog.i("已停止");
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }
    }

    /** 启动/重载失败后的清理（调用方持有 lock）。 */
    private void cleanupAfterFailure() {
        if (commandServer != null) {
            lastIntentionalCloseMs = System.currentTimeMillis();
            try {
                commandServer.closeService();
            } catch (Exception ignored) {
            }
            try {
                commandServer.close();
            } catch (Exception ignored) {
            }
            commandServer = null;
        }
        closeTunFd();
        unregisterNetworkCallback();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void closeTunFd() {
        ParcelFileDescriptor fd = tunFd;
        tunFd = null;
        if (fd != null) {
            try {
                fd.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void ensureLibboxSetup() throws Exception {
        if (libboxSetupDone) {
            return;
        }
        SetupOptions options = new SetupOptions();
        options.setBasePath(getFilesDir().getAbsolutePath());
        options.setWorkingPath(getFilesDir().getAbsolutePath());
        options.setTempPath(getCacheDir().getAbsolutePath());
        options.setFixAndroidStack(true);
        options.setAppVersion("2.0");
        Libbox.setup(options);
        libboxSetupDone = true;
    }

    private String buildConfigFromPrefs() {
        SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String link = prefs.getString(MainActivity.KEY_LINK, "");
        String mode = prefs.getString(MainActivity.KEY_MODE, "rule");
        NodeConfig.Node node = NodeConfig.parseVlessLink(link);
        // 内核日志落盘到应用私有目录，界面「日志」可查看
        return NodeConfig.buildConfig(node, mode,
                AppLog.singBoxLogFile(this).getAbsolutePath());
    }

    private String currentNodeName() {
        try {
            SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
            return NodeConfig.parseVlessLink(
                    prefs.getString(MainActivity.KEY_LINK, "")).name;
        } catch (Exception e) {
            return "我的服务器";
        }
    }

    private String currentModeLabel() {
        SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        return "global".equals(prefs.getString(MainActivity.KEY_MODE, "rule"))
                ? "全局模式" : "规则模式";
    }

    private static String friendlyError(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            message = e.getClass().getSimpleName();
        }
        return message;
    }

    private void setStatus(int newStatus, String message) {
        status = newStatus;
        statusMessage = message;
    }

    private void setHealth(int state, String message) {
        healthState = state;
        healthMessage = message;
    }

    // ---------------------------------------------------------------- 自愈：健康检查

    private void startHealthThread() {
        if (healthThreadRunning) {
            return;
        }
        healthThreadRunning = true;
        Thread thread = new Thread(this::healthLoop, "health-check");
        thread.setDaemon(true);
        thread.start();
    }

    private void healthLoop() {
        try {
            Thread.sleep(PROBE_FIRST_DELAY_MS);
            while (wantedRunning) {
                if (status == STATUS_STARTED) {
                    probeOnce();
                } else if (status == STATUS_ERROR && wantedRunning) {
                    // 自动重连也失败时，每分钟重试一次拉起（用户点关即停）
                    AppLog.w("健康检查：服务处于错误状态，尝试重新拉起");
                    worker.execute(this::startInternal);
                }
                Thread.sleep(PROBE_INTERVAL_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            healthThreadRunning = false;
        }
    }

    private void probeOnce() {
        if (findCurrentDefaultNetwork() == null) {
            // 底层网络本身没了（飞行模式/无信号）：不计失败，等网络回来
            setHealth(HEALTH_PROBING, "等待底层网络恢复…");
            return;
        }
        long begin = System.currentTimeMillis();
        boolean ok = httpProbe();
        long elapsed = System.currentTimeMillis() - begin;
        if (ok) {
            lastProbeLatencyMs = elapsed;
        }
        HealthMonitor.Action action =
                healthMonitor.onProbeResult(ok, System.currentTimeMillis());
        if (ok) {
            setHealth(HEALTH_OK, "专线正常 · 探测 " + elapsed + " ms");
        } else if (action == HealthMonitor.Action.RESTART) {
            autoReconnectCount = healthMonitor.restartCount();
            AppLog.w("健康检查连续失败 " + HealthMonitor.FAIL_THRESHOLD
                    + " 次，自动重启内核（第 " + autoReconnectCount + " 次）");
            setHealth(HEALTH_RECONNECTING, "探测连续失败，自动重连中…");
            updateNotification("自动重连中…");
            worker.execute(this::restartKernelInternal);
        } else {
            setHealth(HEALTH_PROBING, "探测失败 "
                    + healthMonitor.consecutiveFailures() + "/"
                    + HealthMonitor.FAIL_THRESHOLD + "，继续观察…");
            AppLog.w("健康探测失败（连续 "
                    + healthMonitor.consecutiveFailures() + " 次）");
        }
    }

    /** 经代理（本应用流量走 TUN）请求轻量端点，204/2xx/3xx 视为通。 */
    private boolean httpProbe() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(PROBE_URL).openConnection();
            conn.setConnectTimeout(PROBE_TIMEOUT_MS);
            conn.setReadTimeout(PROBE_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            int code = conn.getResponseCode();
            try (InputStream in = conn.getInputStream()) {
                byte[] buffer = new byte[1024];
                //noinspection StatementWithEmptyBody
                while (in.read(buffer) >= 0) {
                }
            } catch (IOException ignored) {
            }
            return code >= 200 && code < 400;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 自动重连：完整 stop/start 内核（区别于 reload 的原地重载）。 */
    private void restartKernelInternal() {
        synchronized (lock) {
            if (!wantedRunning) {
                return;
            }
            lastKernelRestartMs = System.currentTimeMillis();
            setStatus(STATUS_STARTING, "自动重连中…");
            try {
                if (commandServer != null) {
                    lastIntentionalCloseMs = System.currentTimeMillis();
                    try {
                        commandServer.closeService();
                    } catch (Exception ignored) {
                    }
                    try {
                        commandServer.close();
                    } catch (Exception ignored) {
                    }
                    commandServer = null;
                }
                closeTunFd();
                String config = buildConfigFromPrefs();
                ensureLibboxSetup();
                Libbox.checkConfig(config);
                commandServer = Libbox.newCommandServer(this, this);
                commandServer.start();
                commandServer.startOrReloadService(config, new OverrideOptions());
                startedAtMs = System.currentTimeMillis();
                healthMonitor.resetFailures();
                setHealth(HEALTH_OK, "自动重连成功，待探测确认");
                setStatus(STATUS_STARTED, "已连接");
                updateNotification("已连接 · " + currentNodeName()
                        + " · " + currentModeLabel());
                AppLog.i("自动重连成功");
            } catch (Exception e) {
                AppLog.e("自动重连失败", e);
                // 不 stopSelf：保持前台保活，健康线程下一轮（30s）再拉起；
                // 用户点关会置 wantedRunning=false 并走正常停止
                if (commandServer != null) {
                    lastIntentionalCloseMs = System.currentTimeMillis();
                    try {
                        commandServer.closeService();
                    } catch (Exception ignored) {
                    }
                    try {
                        commandServer.close();
                    } catch (Exception ignored) {
                    }
                    commandServer = null;
                }
                closeTunFd();
                setHealth(HEALTH_RECONNECTING, "自动重连失败，稍后重试…");
                setStatus(STATUS_ERROR, "出错：" + friendlyError(e));
                updateNotification("自动重连中…");
            }
        }
    }

    // ---------------------------------------------------------------- 通知

    private void createNotificationChannel() {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "专线连接", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("小满专线连接状态");
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPending = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, ProxyVpnService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("小满专线")
                .setContentText(text)
                .setContentIntent(openPending)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        null, "关闭", stopPending).build())
                .build();
    }

    private void startForegroundWithNotification(String text) {
        Notification notification = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(String text) {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }

    // ---------------------------------------------------------------- PlatformInterface

    @Override
    public void autoDetectInterfaceControl(int fd) {
        if (!protect(fd)) {
            Log.w(TAG, "protect(fd) 失败: " + fd);
        }
    }

    @Override
    public int openTun(TunOptions options) throws Exception {
        if (prepare(this) != null) {
            throw new Exception("缺少 VPN 授权，请重新打开开关授权");
        }
        Builder builder = new Builder()
                .setSession("小满专线")
                .setMtu(options.getMTU());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false);
        }

        boolean hasInet4 = addAddresses(builder, options.getInet4Address());
        boolean hasInet6 = addAddresses(builder, options.getInet6Address());

        if (options.getAutoRoute()) {
            String dnsMode = options.getDNSMode() == null
                    ? "" : options.getDNSMode().getValue();
            if (!Libbox.DNSModeDisabled.equals(dnsMode)) {
                StringIterator dnsServers = options.getDNSServerAddress();
                while (dnsServers != null && dnsServers.hasNext()) {
                    String dns = dnsServers.next();
                    if (dns != null && !dns.isEmpty()) {
                        builder.addDnsServer(dns);
                    }
                }
            }
            // 简化：全量路由进 TUN，私网/国内直连由 sing-box 路由规则处理
            if (hasInet4) {
                builder.addRoute("0.0.0.0", 0);
            }
            if (hasInet6) {
                builder.addRoute("::", 0);
            }

            StringIterator include = options.getIncludePackage();
            while (include != null && include.hasNext()) {
                String pkg = include.next();
                try {
                    builder.addAllowedApplication(pkg);
                } catch (PackageManager.NameNotFoundException e) {
                    Log.w(TAG, "addAllowedApplication 失败: " + pkg);
                }
            }
            StringIterator exclude = options.getExcludePackage();
            while (exclude != null && exclude.hasNext()) {
                String pkg = exclude.next();
                try {
                    builder.addDisallowedApplication(pkg);
                } catch (PackageManager.NameNotFoundException e) {
                    Log.w(TAG, "addDisallowedApplication 失败: " + pkg);
                }
            }
        }

        ParcelFileDescriptor pfd = builder.establish();
        if (pfd == null) {
            throw new Exception("VPN 建立失败（授权可能已被撤销）");
        }
        // 与 SFA 一致：只替换引用，旧 fd 由 Go 侧关闭；新 establish 会顶替旧 VPN 接口
        tunFd = pfd;
        return pfd.getFd();
    }

    private boolean addAddresses(Builder builder, RoutePrefixIterator iterator) {
        boolean added = false;
        while (iterator != null && iterator.hasNext()) {
            RoutePrefix prefix = iterator.next();
            builder.addAddress(prefix.address(), prefix.prefix());
            added = true;
        }
        return added;
    }

    @Override
    public NetworkInterfaceIterator getInterfaces() throws Exception {
        List<NetworkInterface> result = new ArrayList<>();
        List<java.net.NetworkInterface> javaInterfaces = new ArrayList<>();
        Enumeration<java.net.NetworkInterface> enumeration =
                java.net.NetworkInterface.getNetworkInterfaces();
        if (enumeration != null) {
            while (enumeration.hasMoreElements()) {
                javaInterfaces.add(enumeration.nextElement());
            }
        }

        Network[] networks = connectivity.getAllNetworks();
        if (networks == null) {
            return Iterators.interfaces(result);
        }
        for (Network network : networks) {
            LinkProperties linkProperties = connectivity.getLinkProperties(network);
            NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
            if (linkProperties == null || capabilities == null) {
                continue;
            }
            String name = linkProperties.getInterfaceName();
            if (name == null) {
                continue;
            }
            java.net.NetworkInterface javaInterface = null;
            for (java.net.NetworkInterface candidate : javaInterfaces) {
                if (name.equals(candidate.getName())) {
                    javaInterface = candidate;
                    break;
                }
            }
            if (javaInterface == null) {
                continue;
            }

            List<String> dnsServers = new ArrayList<>();
            for (InetAddress dns : linkProperties.getDnsServers()) {
                if (dns.getHostAddress() != null) {
                    dnsServers.add(dns.getHostAddress());
                }
            }
            List<String> gateways = new ArrayList<>();
            for (RouteInfo route : linkProperties.getRoutes()) {
                if (route.getDestination() != null
                        && route.getDestination().getPrefixLength() == 0
                        && route.getGateway() != null
                        && !route.getGateway().isAnyLocalAddress()
                        && route.getGateway().getHostAddress() != null) {
                    gateways.add(route.getGateway().getHostAddress());
                }
            }
            int type;
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                type = Libbox.InterfaceTypeWIFI;
            } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                type = Libbox.InterfaceTypeCellular;
            } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                type = Libbox.InterfaceTypeEthernet;
            } else {
                type = Libbox.InterfaceTypeOther;
            }
            int mtu = 0;
            try {
                mtu = javaInterface.getMTU();
            } catch (Exception e) {
                Log.w(TAG, "getMTU 失败: " + name);
            }
            List<String> addresses = new ArrayList<>();
            for (InterfaceAddress interfaceAddress : javaInterface.getInterfaceAddresses()) {
                InetAddress address = interfaceAddress.getAddress();
                String host = address instanceof Inet6Address
                        ? Inet6Address.getByAddress(address.getAddress()).getHostAddress()
                        : address.getHostAddress();
                if (host != null) {
                    addresses.add(host + "/" + interfaceAddress.getNetworkPrefixLength());
                }
            }
            int flags = 0;
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags |= OsConstants.IFF_UP | OsConstants.IFF_RUNNING;
            }
            try {
                if (javaInterface.isLoopback()) {
                    flags |= OsConstants.IFF_LOOPBACK;
                }
                if (javaInterface.isPointToPoint()) {
                    flags |= OsConstants.IFF_POINTOPOINT;
                }
                if (javaInterface.supportsMulticast()) {
                    flags |= OsConstants.IFF_MULTICAST;
                }
            } catch (Exception ignored) {
            }
            boolean metered = !capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_METERED);

            NetworkInterface iface = new NetworkInterface();
            iface.setIndex(javaInterface.getIndex());
            iface.setMTU(mtu);
            iface.setName(name);
            iface.setAddresses(Iterators.strings(addresses));
            iface.setFlags(flags);
            iface.setType(type);
            iface.setDNSServer(Iterators.strings(dnsServers));
            iface.setGateway(Iterators.strings(gateways));
            iface.setMetered(metered);
            result.add(iface);
        }
        return Iterators.interfaces(result);
    }

    @Override
    public void startDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        interfaceListener = listener;
        // 先把当前默认网络推给 Go，再注册变化回调
        Network current = findCurrentDefaultNetwork();
        if (current != null) {
            defaultNetwork = current;
            pushDefaultInterface(current);
        } else {
            listener.updateDefaultInterface("", -1, false, false);
        }
        registerNetworkCallback();
    }

    @Override
    public void closeDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        if (interfaceListener == listener) {
            interfaceListener = null;
        }
        unregisterNetworkCallback();
    }

    private Network findCurrentDefaultNetwork() {
        Network active = connectivity.getActiveNetwork();
        if (active != null && !isVpnNetwork(active)) {
            return active;
        }
        Network[] networks = connectivity.getAllNetworks();
        if (networks != null) {
            for (Network network : networks) {
                NetworkCapabilities capabilities =
                        connectivity.getNetworkCapabilities(network);
                if (capabilities != null
                        && capabilities.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && !capabilities.hasTransport(
                                NetworkCapabilities.TRANSPORT_VPN)) {
                    return network;
                }
            }
        }
        return null;
    }

    private boolean isVpnNetwork(Network network) {
        NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
        return capabilities == null
                || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    private void registerNetworkCallback() {
        unregisterNetworkCallback();
        networkThread = new HandlerThread("network-callback");
        networkThread.start();
        networkHandler = new Handler(networkThread.getLooper());

        NetworkRequest request = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();

        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                Network previous = defaultNetwork;
                defaultNetwork = network;
                pushDefaultInterface(network);
                // WiFi↔5G 切换：接口已更新，再防抖重载内核刷新连接
                //（旧连接绑在已消失的接口上，是“切网后没网”的常见原因）
                long now = System.currentTimeMillis();
                if (previous != null && !previous.equals(network)
                        && status == STATUS_STARTED && wantedRunning
                        && now - startedAtMs > 15_000L
                        && now - lastKernelRestartMs > 20_000L) {
                    int token = ++networkChangeToken;
                    AppLog.i("底层网络切换，准备重连");
                    Handler handler = networkHandler;
                    if (handler != null) {
                        handler.postDelayed(() -> {
                            if (token == networkChangeToken
                                    && status == STATUS_STARTED && wantedRunning) {
                                setHealth(HEALTH_RECONNECTING, "网络切换，自动重连中…");
                                worker.execute(ProxyVpnService.this::reloadInternal);
                            }
                        }, 2_000L);
                    }
                }
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                if (network.equals(defaultNetwork)) {
                    pushDefaultInterface(network);
                }
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                if (network.equals(defaultNetwork)) {
                    pushDefaultInterface(network);
                }
            }

            @Override
            public void onLost(Network network) {
                if (network.equals(defaultNetwork)) {
                    defaultNetwork = null;
                    InterfaceUpdateListener listener = interfaceListener;
                    if (listener != null) {
                        listener.updateDefaultInterface("", -1, false, false);
                    }
                }
            }
        };

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                connectivity.registerBestMatchingNetworkCallback(
                        request, networkCallback, networkHandler);
            } else {
                // requestNetwork 需要 CHANGE_NETWORK_STATE 权限（manifest 已声明）
                connectivity.requestNetwork(request, networkCallback, networkHandler);
            }
        } catch (Exception e) {
            Log.w(TAG, "注册默认网络监听失败", e);
        }
    }

    private void unregisterNetworkCallback() {
        if (networkCallback != null) {
            try {
                connectivity.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {
            }
            networkCallback = null;
        }
        if (networkThread != null) {
            networkThread.quitSafely();
            networkThread = null;
            networkHandler = null;
        }
    }

    private void pushDefaultInterface(Network network) {
        InterfaceUpdateListener listener = interfaceListener;
        if (listener == null || network == null) {
            return;
        }
        for (int attempt = 0; attempt < 10; attempt++) {
            LinkProperties linkProperties = connectivity.getLinkProperties(network);
            if (linkProperties != null && linkProperties.getInterfaceName() != null) {
                String name = linkProperties.getInterfaceName();
                try {
                    java.net.NetworkInterface javaInterface =
                            java.net.NetworkInterface.getByName(name);
                    if (javaInterface != null) {
                        NetworkCapabilities capabilities =
                                connectivity.getNetworkCapabilities(network);
                        boolean metered = capabilities == null || !capabilities.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                        listener.updateDefaultInterface(
                                name, javaInterface.getIndex(), metered, metered);
                        return;
                    }
                } catch (Exception ignored) {
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        Log.w(TAG, "无法解析默认网络接口");
    }

    @Override
    public LocalDNSTransport localDNSTransport() {
        // DNS 走配置里的 remote/local 服务器，不接管本地解析
        return null;
    }

    @Override
    public WIFIState readWIFIState() {
        // 配置里没有 Wi-Fi 相关规则，返回空状态即可（避免定位权限）
        return new WIFIState("", "");
    }

    @Override
    public ConnectionOwner findConnectionOwner(int ipProtocol, String sourceAddress,
                                               int sourcePort, String destinationAddress,
                                               int destinationPort) throws Exception {
        throw new Exception("not supported");
    }

    @Override
    public boolean usePlatformAutoDetectInterfaceControl() {
        return true;
    }

    @Override
    public boolean underNetworkExtension() {
        return false;
    }

    @Override
    public boolean underAppStore() {
        return false;
    }

    @Override
    public boolean includeAllNetworks() {
        return false;
    }

    @Override
    public void clearDNSCache() {
    }

    @Override
    public void sendNotification(io.nekohasekai.libbox.Notification notification) {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        String title = notification.getTitle();
        String body = notification.getBody();
        Notification built = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title == null || title.isEmpty() ? "小满专线" : title)
                .setContentText(body == null ? "" : body)
                .setAutoCancel(true)
                .build();
        manager.notify(1000 + notification.getTypeID(), built);
    }

    @Override
    public void cancelNotification(String identifier, int typeID) {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(1000 + typeID);
        }
    }

    @Override
    public boolean usePlatformShell() {
        return false;
    }

    @Override
    public void checkPlatformShell() throws Exception {
        throw new Exception("not supported");
    }

    @Override
    public ShellSession openShellSession(PlatformUser user, String command,
                                         StringIterator environ, String term,
                                         int rows, int cols) throws Exception {
        throw new Exception("not supported");
    }

    @Override
    public PlatformUser lookupUser(String username) throws Exception {
        throw new Exception("not supported");
    }

    @Override
    public String lookupSFTPServer() throws Exception {
        throw new Exception("not supported");
    }

    @Override
    public String readSystemSSHHostKey() throws Exception {
        throw new Exception("not supported");
    }

    @Override
    public String tailscaleHostname() {
        return "";
    }

    @Override
    public boolean usePlatformBridge() {
        return false;
    }

    @Override
    public BridgeSession createBridge(BridgeOptions options) throws Exception {
        throw new Exception("not supported");
    }

    @Override
    public void registerMyInterface(String name) {
    }

    @Override
    public void startNeighborMonitor(NeighborUpdateListener listener) {
    }

    @Override
    public void closeNeighborMonitor(NeighborUpdateListener listener) {
    }

    // ---------------------------------------------------------------- CommandServerHandler

    @Override
    public void serviceStop() {
        // 我们主动 closeService（停止/自动重启）也会触发此回调，5 秒内忽略，
        // 否则会把刚自动重启好的服务又停掉
        if (System.currentTimeMillis() - lastIntentionalCloseMs < 5_000L
                || !wantedRunning) {
            return;
        }
        // 内核异常自停：不退出服务，标错误让健康线程下一轮拉起
        AppLog.w("内核异常停止，等待健康检查拉起");
        closeTunFd();
        setHealth(HEALTH_RECONNECTING, "内核已停止，自动重连中…");
        setStatus(STATUS_ERROR, "内核已停止，自动重连中…");
        updateNotification("自动重连中…");
    }

    @Override
    public void serviceReload() throws Exception {
        synchronized (lock) {
            if (commandServer != null) {
                String config = buildConfigFromPrefs();
                commandServer.startOrReloadService(config, new OverrideOptions());
            }
        }
    }

    @Override
    public SystemProxyStatus getSystemProxyStatus() {
        SystemProxyStatus proxyStatus = new SystemProxyStatus();
        proxyStatus.setAvailable(false);
        proxyStatus.setEnabled(false);
        return proxyStatus;
    }

    @Override
    public void setSystemProxyEnabled(boolean enabled) {
    }

    @Override
    public int connectSSHAgent() {
        return -1;
    }

    @Override
    public void triggerNativeCrash() {
        Log.w(TAG, "triggerNativeCrash 被调用（已忽略）");
    }

    @Override
    public void writeDebugMessage(String message) {
        Log.d(TAG, message);
    }
}
