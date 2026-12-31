package com.xiaoman.proxy;

import android.animation.ValueAnimator;
import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.OvershootInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 小满专线主界面（v2 推倒重做）：展示馆设计系统——暖黑底+哑光金铜、
 * 光晕漂移+噪点背景、呼吸光晕大开关、毛玻璃卡片、弹簧按压动效。
 * 版式：顶栏 → 状态 → 大开关 → 健康胶囊 → 模式分段 → 延迟/网速双卡
 * → 节点信息卡 → 电池白名单提示 → 操作行。
 */
public class MainActivity extends Activity {

    public static final String PREFS = "xiaoman_proxy";
    public static final String KEY_LINK = "link";
    public static final String KEY_MODE = "mode";

    private static final int REQUEST_VPN = 1001;
    private static final int REQUEST_NOTIFICATIONS = 1002;
    private static final String VERSION_LABEL = "v2.0";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 500);
        }
    };

    private LinearLayout root;
    private boolean showingImport;

    // 主界面控件
    private TextView statusView;
    private TextView statusSubView;
    private PowerButtonView powerButton;
    private TextView healthPill;
    private View segmentIndicator;
    private TextView ruleModeLabel;
    private TextView globalModeLabel;
    private TextView latencyValue;
    private View latencyDot;
    private long displayedLatencyMs = -1;
    private SparklineView speedSparkline;
    private final java.util.List<Long> speedSamples = new java.util.ArrayList<>();
    private TextView latencySub;
    private SparklineView sparkline;
    private TextView speedDownValue;
    private TextView speedUpValue;
    private Button speedButton;
    private TextView nodeInfoView;
    private LinearLayout batteryBanner;

    // 延迟探测
    private final Latency.History latencyHistory = new Latency.History();
    private volatile boolean latencyRunning;
    private volatile long httpLatencyMs = -1;
    private Thread latencyThread;

    // 网速测试
    private final ExecutorService speedExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean speedTesting;
    private volatile boolean speedCancelled;
    private volatile HttpURLConnection speedConnection;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLog.init(this);

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Theme.BG);
        frame.addView(new GlowBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setVerticalScrollBarEnabled(false);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(32));
        scrollView.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        frame.addView(scrollView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(frame);
        // 状态栏融入暖黑底
        getWindow().setStatusBarColor(Theme.BG);
        getWindow().setNavigationBarColor(Theme.BG);

        if (savedLink().isEmpty()) {
            showImport(false);
        } else {
            showMain();
        }
        if (!prefs().getBoolean("notif_asked", false)) {
            prefs().edit().putBoolean("notif_asked", true).apply();
            requestNotificationPermissionIfNeeded();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(poller);
        handler.post(poller);
        startLatencyProbe();
        refreshBatteryBanner();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(poller);
        latencyRunning = false;
        if (latencyThread != null) {
            latencyThread.interrupt();
        }
        super.onPause();
    }

    // ---------------------------------------------------------------- 顶栏

    private void addHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.BOTTOM);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView eyebrow = text("XIAOMAN PROXY", 11, Theme.ACCENT);
        eyebrow.setTypeface(Typeface.DEFAULT_BOLD);
        eyebrow.setLetterSpacing(0.22f);
        titles.addView(eyebrow);
        TextView title = text("小满专线", 30, Theme.INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(title);
        TextView subtitle = text("只连自建服务器 · 一键开关", 13, Theme.INK2);
        titles.addView(subtitle);
        header.addView(titles, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView badge = text(VERSION_LABEL, 11, Theme.INK2);
        badge.setTypeface(Typeface.MONOSPACE);
        badge.setPadding(dp(12), dp(6), dp(12), dp(6));
        badge.setBackground(pillBackground(Color.argb(13, 255, 255, 255), Theme.LINE));
        header.addView(badge);
        root.addView(header, matchWrap());
    }

    // ---------------------------------------------------------------- 导入界面

    private void showImport(boolean canCancel) {
        showingImport = true;
        root.removeAllViews();
        addHeader();

        LinearLayout card = glassCard();
        LinearLayout.LayoutParams cardParams = matchWrap();
        cardParams.topMargin = dp(28);
        root.addView(card, cardParams);

        TextView cardTitle = text("导入节点", 19, Theme.INK);
        cardTitle.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(cardTitle);
        TextView hint = text("粘贴服务器生成的 vless:// 链接（只支持 Reality 节点），"
                + "导入后只保存在本机。", 13, Theme.INK2);
        hint.setPadding(0, dp(6), 0, dp(16));
        card.addView(hint);

        EditText input = new EditText(this);
        input.setHint("vless://…");
        input.setHintTextColor(Theme.INK3);
        input.setTextColor(Theme.INK);
        input.setTextSize(14);
        input.setMinLines(3);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setBackground(roundedBackground(Theme.BG2, Theme.LINE, 16));
        int innerPad = dp(14);
        input.setPadding(innerPad, innerPad, innerPad, innerPad);
        card.addView(input, matchWrap());

        TextView errorView = text("", 13, Theme.RED);
        errorView.setPadding(0, dp(10), 0, 0);
        card.addView(errorView);

        Button importButton = primaryButton("导入节点");
        LinearLayout.LayoutParams importParams = matchWrap();
        importParams.topMargin = dp(16);
        card.addView(importButton, importParams);
        importButton.setOnClickListener(v -> {
            String link = input.getText().toString().trim();
            try {
                NodeConfig.Node node = NodeConfig.parseVlessLink(link);
                prefs().edit().putString(KEY_LINK, link).apply();
                latencyHistory.clear();
                Toast.makeText(this, "已导入：" + node.name, Toast.LENGTH_SHORT).show();
                boolean wasRunning = isRunning();
                showMain();
                if (wasRunning) {
                    sendServiceAction(ProxyVpnService.ACTION_RELOAD);
                }
            } catch (IllegalArgumentException e) {
                errorView.setText(e.getMessage());
            }
        });

        if (canCancel) {
            Button cancelButton = ghostButton("取消");
            LinearLayout.LayoutParams cancelParams = matchWrap();
            cancelParams.topMargin = dp(10);
            card.addView(cancelButton, cancelParams);
            cancelButton.setOnClickListener(v -> showMain());
        }
    }

    // ---------------------------------------------------------------- 主界面

    private void showMain() {
        showingImport = false;
        root.removeAllViews();
        addHeader();

        // 状态大字
        statusView = text("未连接", 26, Theme.INK);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusParams = matchWrap();
        statusParams.topMargin = dp(26);
        root.addView(statusView, statusParams);
        statusSubView = text("", 13, Theme.INK2);
        statusSubView.setGravity(Gravity.CENTER);
        statusSubView.setPadding(0, dp(2), 0, 0);
        root.addView(statusSubView, matchWrap());

        // 呼吸光晕大开关：占屏宽约 46%（含光晕留白），单列居中大量留白
        powerButton = new PowerButtonView(this);
        int screenWidthDp = Math.round(getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density);
        int size = dp(Math.max(176, Math.min(256, Math.round(screenWidthDp * 0.64f))));
        LinearLayout.LayoutParams powerParams =
                new LinearLayout.LayoutParams(size, size);
        powerParams.gravity = Gravity.CENTER_HORIZONTAL;
        powerParams.topMargin = dp(6);
        root.addView(powerButton, powerParams);
        addSpringPress(powerButton);
        powerButton.setOnClickListener(v -> onToggleClicked());

        // 健康胶囊
        healthPill = text("健康检查未启动", 12, Theme.INK2);
        healthPill.setGravity(Gravity.CENTER);
        healthPill.setPadding(dp(14), dp(7), dp(14), dp(7));
        healthPill.setBackground(pillBackground(
                Color.argb(13, 255, 255, 255), Theme.LINE));
        LinearLayout.LayoutParams pillParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pillParams.gravity = Gravity.CENTER_HORIZONTAL;
        pillParams.topMargin = dp(2);
        pillParams.bottomMargin = dp(24);
        root.addView(healthPill, pillParams);

        // 延迟 / 网速双卡
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.HORIZONTAL);
        grid.addView(buildLatencyCard(), weightedCardParams(0, dp(6)));
        grid.addView(buildSpeedCard(), weightedCardParams(dp(6), 0));
        root.addView(grid, matchWrap());

        // 节点信息卡
        LinearLayout nodeCard = glassCard();
        LinearLayout.LayoutParams nodeParams = matchWrap();
        nodeParams.topMargin = dp(12);
        root.addView(nodeCard, nodeParams);
        TextView nodeTitle = eyebrowText("节点 NODE");
        nodeCard.addView(nodeTitle);
        nodeInfoView = text("", 14, Theme.INK);
        nodeInfoView.setPadding(0, dp(8), 0, 0);
        nodeInfoView.setLineSpacing(dp(4), 1f);
        nodeCard.addView(nodeInfoView);

        // 底部：模式分段控件（滑动指示器）
        LinearLayout.LayoutParams segParams = matchWrap();
        segParams.topMargin = dp(16);
        View segmented = buildSegmented();
        root.addView(segmented, segParams);
        TextView modeHint = text("规则：国内直连、国外走专线　·　全局：全部走专线（局域网除外）",
                12, Theme.INK3);
        modeHint.setGravity(Gravity.CENTER);
        modeHint.setPadding(0, dp(8), 0, dp(8));
        root.addView(modeHint, matchWrap());

        // 电池白名单提示（未加入时显示）
        batteryBanner = buildBatteryBanner();
        LinearLayout.LayoutParams bannerParams = matchWrap();
        bannerParams.topMargin = dp(12);
        root.addView(batteryBanner, bannerParams);

        // 操作行
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionsParams = matchWrap();
        actionsParams.topMargin = dp(16);
        root.addView(actions, actionsParams);
        actions.addView(actionChip("重新导入", v -> showImport(true)),
                weightedCardParams(0, dp(4)));
        actions.addView(actionChip("查看日志", v -> showLogDialog()),
                weightedCardParams(dp(4), dp(4)));
        actions.addView(actionChip("电池白名单", v -> openBatterySettings()),
                weightedCardParams(dp(4), dp(4)));
        TextView clear = actionChip("清除节点", v -> {
            if (isRunning()
                    || ProxyVpnService.status == ProxyVpnService.STATUS_STARTING) {
                sendServiceAction(ProxyVpnService.ACTION_STOP);
            }
            prefs().edit().remove(KEY_LINK).apply();
            latencyHistory.clear();
            Toast.makeText(this, "节点已清除", Toast.LENGTH_SHORT).show();
            showImport(false);
        });
        clear.setTextColor(Theme.RED);
        actions.addView(clear, weightedCardParams(dp(4), 0));

        refreshStatus();
        refreshBatteryBanner();
    }

    private View buildSegmented() {
        FrameLayout container = new FrameLayout(this);
        container.setBackground(pillBackground(
                Color.argb(20, 255, 255, 255), Theme.LINE));
        container.setPadding(dp(4), dp(4), dp(4), dp(4));

        segmentIndicator = new View(this);
        segmentIndicator.setBackground(pillBackground(Theme.ACCENT, Color.TRANSPARENT));
        container.addView(segmentIndicator, new FrameLayout.LayoutParams(
                0, dp(44)));
        // 指示器宽度 = 容器一半，布局后设置
        container.post(() -> {
            int width = (container.getWidth() - dp(8)) / 2;
            FrameLayout.LayoutParams params =
                    (FrameLayout.LayoutParams) segmentIndicator.getLayoutParams();
            params.width = width;
            segmentIndicator.setLayoutParams(params);
            moveSegmentIndicator(false);
        });

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.HORIZONTAL);
        ruleModeLabel = segmentLabel("规则模式");
        globalModeLabel = segmentLabel("全局模式");
        labels.addView(ruleModeLabel, new LinearLayout.LayoutParams(
                0, dp(44), 1f));
        labels.addView(globalModeLabel, new LinearLayout.LayoutParams(
                0, dp(44), 1f));
        container.addView(labels, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        ruleModeLabel.setOnClickListener(v -> switchMode("rule"));
        globalModeLabel.setOnClickListener(v -> switchMode("global"));
        return container;
    }

    private TextView segmentLabel(String label) {
        TextView view = text(label, 15, Theme.INK2);
        view.setGravity(Gravity.CENTER);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setClickable(true);
        return view;
    }

    private void moveSegmentIndicator(boolean animate) {
        if (segmentIndicator == null || segmentIndicator.getWidth() == 0) {
            return;
        }
        boolean ruleMode = !"global".equals(currentMode());
        float targetX = ruleMode ? 0 : segmentIndicator.getWidth();
        if (animate) {
            segmentIndicator.animate().translationX(targetX)
                    .setDuration(320)
                    .setInterpolator(new OvershootInterpolator(1.1f))
                    .start();
        } else {
            segmentIndicator.setTranslationX(targetX);
        }
        if (ruleModeLabel != null) {
            ruleModeLabel.setTextColor(ruleMode ? Theme.ACCENT_INK : Theme.INK2);
            globalModeLabel.setTextColor(ruleMode ? Theme.INK2 : Theme.ACCENT_INK);
        }
    }

    private LinearLayout buildLatencyCard() {
        LinearLayout card = glassCard();
        card.addView(eyebrowText("延迟 LATENCY"));
        LinearLayout valueRow = new LinearLayout(this);
        valueRow.setOrientation(LinearLayout.HORIZONTAL);
        valueRow.setGravity(Gravity.CENTER_VERTICAL);
        latencyDot = new View(this);
        LinearLayout.LayoutParams dotParams =
                new LinearLayout.LayoutParams(dp(8), dp(8));
        dotParams.rightMargin = dp(8);
        dotParams.topMargin = dp(6);
        valueRow.addView(latencyDot, dotParams);
        setLatencyDotColor(Theme.INK3);
        latencyValue = text("-- ms", 26, Theme.INK);
        // 等宽 tabular 数字，数值变化不抖
        latencyValue.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        latencyValue.setPadding(0, dp(6), 0, 0);
        valueRow.addView(latencyValue);
        card.addView(valueRow);
        latencySub = text("节点 TCP 探测中…", 12, Theme.INK2);
        card.addView(latencySub);
        sparkline = new SparklineView(this);
        LinearLayout.LayoutParams sparkParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        sparkParams.topMargin = dp(10);
        card.addView(sparkline, sparkParams);
        return card;
    }

    private LinearLayout buildSpeedCard() {
        LinearLayout card = glassCard();
        card.addView(eyebrowText("网速 SPEED"));
        speedDownValue = text("-- Mbps", 26, Theme.INK);
        speedDownValue.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        speedDownValue.setPadding(0, dp(6), 0, 0);
        card.addView(speedDownValue);
        speedUpValue = text("上传 -- Mbps", 12, Theme.INK2);
        card.addView(speedUpValue);
        // 次级操作幽灵按钮，只让大开关发光
        speedButton = ghostButton("一键测速");
        speedButton.setTextColor(Theme.ACCENT);
        speedSparkline = new SparklineView(this);
        LinearLayout.LayoutParams speedSparkParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        speedSparkParams.topMargin = dp(8);
        card.addView(speedSparkline, speedSparkParams);
        LinearLayout.LayoutParams buttonParams = matchWrap();
        buttonParams.topMargin = dp(10);
        card.addView(speedButton, buttonParams);
        speedButton.setOnClickListener(v -> {
            if (speedTesting) {
                cancelSpeedTest();
            } else {
                startSpeedTest();
            }
        });
        TextView note = text("经专线测速，约占用 35 MB 流量", 11, Theme.INK3);
        note.setPadding(0, dp(8), 0, 0);
        card.addView(note);
        return card;
    }

    private LinearLayout buildBatteryBanner() {
        LinearLayout banner = glassCard();
        banner.setBackground(roundedBackground(
                Color.argb(28, 0xC9, 0xA8, 0x6A),
                Theme.withAlpha(Theme.ACCENT, 70), 24));
        TextView title = text("建议加入电池白名单", 15, Theme.INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        banner.addView(title);
        TextView body = text("国产 ROM 可能在后台杀掉专线服务，表现为“用着用着没网”。"
                + "允许后台运行/忽略电池优化可明显改善。", 13, Theme.INK2);
        body.setPadding(0, dp(4), 0, dp(12));
        banner.addView(body);
        Button button = ghostButton("去设置");
        button.setTextColor(Theme.ACCENT);
        banner.addView(button, matchWrap());
        button.setOnClickListener(v -> openBatterySettings());
        return banner;
    }

    private void refreshBatteryBanner() {
        if (batteryBanner == null || showingImport) {
            return;
        }
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean ignoring = power != null
                && power.isIgnoringBatteryOptimizations(getPackageName());
        batteryBanner.setVisibility(ignoring ? View.GONE : View.VISIBLE);
    }

    private void openBatterySettings() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Toast.makeText(this, "请在系统设置里手动允许后台运行",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    // ---------------------------------------------------------------- 日志

    private void showLogDialog() {
        String appTail = AppLog.readTail(
                new java.io.File(AppLog.logDir(this), "app.log"), 24 * 1024);
        String coreTail = AppLog.readTail(AppLog.singBoxLogFile(this), 24 * 1024);
        String content = "日志目录：" + AppLog.logDir(this).getAbsolutePath()
                + "\n\n—— 应用日志 app.log ——\n" + appTail
                + "\n\n—— 内核日志 sing-box.log ——\n" + coreTail;
        TextView view = new TextView(this);
        view.setText(content);
        view.setTextSize(11);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextColor(Theme.INK);
        view.setPadding(dp(16), dp(12), dp(16), dp(12));
        view.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Theme.BG2);
        scroll.addView(view);
        new AlertDialog.Builder(this)
                .setTitle("运行日志")
                .setView(scroll)
                .setPositiveButton("复制全部", (dialog, which) -> {
                    ClipboardManager clipboard = (ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(
                                ClipData.newPlainText("小满专线日志", content));
                        Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    // ---------------------------------------------------------------- 延迟探测

    private void startLatencyProbe() {
        if (latencyThread != null && latencyThread.isAlive()) {
            latencyRunning = true;
            return;
        }
        latencyRunning = true;
        latencyThread = new Thread(() -> {
            int tick = 0;
            while (latencyRunning) {
                try {
                    String link = savedLink();
                    if (!link.isEmpty() && !showingImport) {
                        NodeConfig.Node node = NodeConfig.parseVlessLink(link);
                        long tcpMs = tcpLatency(node.server, node.port);
                        latencyHistory.add(tcpMs);
                        // 每 20 秒补一次经代理 HTTP 延迟（已连接时）
                        if (tick % 4 == 0 && isRunning()) {
                            httpLatencyMs = httpLatency();
                        } else if (!isRunning()) {
                            httpLatencyMs = -1;
                        }
                        handler.post(this::refreshLatencyViews);
                    }
                } catch (Exception ignored) {
                }
                tick++;
                try {
                    Thread.sleep(5_000L);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "latency-probe");
        latencyThread.setDaemon(true);
        latencyThread.start();
    }

    /** TCP 连接节点计时。服务器直连规则保证不绕代理（未连接时亦为直连）。 */
    private long tcpLatency(String host, int port) {
        long begin = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 3_000);
            return System.currentTimeMillis() - begin;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 经代理 HTTP 探测延迟（本应用流量走 TUN）。 */
    private long httpLatency() {
        HttpURLConnection conn = null;
        long begin = System.currentTimeMillis();
        try {
            conn = (HttpURLConnection) new URL(
                    "https://www.gstatic.com/generate_204").openConnection();
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(5_000);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            return code >= 200 && code < 400
                    ? System.currentTimeMillis() - begin : -1;
        } catch (Exception e) {
            return -1;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private void setLatencyDotColor(int color) {
        if (latencyDot == null) {
            return;
        }
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color);
        latencyDot.setBackground(dot);
    }

    private void refreshLatencyViews() {
        if (showingImport || latencyValue == null) {
            return;
        }
        long latest = latencyHistory.latest();
        setLatencyDotColor(Theme.latencyColor(latest));
        if (latest < 0) {
            displayedLatencyMs = -1;
            latencyValue.setText("不通");
            latencyValue.setTextColor(Theme.RED);
        } else {
            latencyValue.setTextColor(Theme.latencyColor(latest));
            // 数字滚动插值（300ms），配合等宽字体不抖
            long from = displayedLatencyMs < 0 ? latest : displayedLatencyMs;
            displayedLatencyMs = latest;
            if (from == latest) {
                latencyValue.setText(latest + " ms");
            } else {
                ValueAnimator animator = ValueAnimator.ofFloat(from, latest);
                animator.setDuration(300);
                animator.addUpdateListener(a -> {
                    if (latencyValue != null) {
                        latencyValue.setText(Math.round(
                                (Float) a.getAnimatedValue()) + " ms");
                    }
                });
                animator.start();
            }
        }
        String sub = "节点 TCP · " + Latency.gradeLabel(latest);
        if (httpLatencyMs >= 0) {
            sub += "　经代理 " + httpLatencyMs + " ms";
        }
        latencySub.setText(sub);
        sparkline.setValues(latencyHistory.snapshot());
    }

    // ---------------------------------------------------------------- 网速测试

    private void startSpeedTest() {
        if (!isRunning()) {
            Toast.makeText(this, "未连接专线，测的将是直连速度",
                    Toast.LENGTH_LONG).show();
        }
        speedTesting = true;
        speedCancelled = false;
        speedSamples.clear();
        if (speedSparkline != null) {
            speedSparkline.setValues(new java.util.ArrayList<>());
        }
        speedButton.setText("取消测速");
        speedDownValue.setText("测速中…");
        speedUpValue.setText("下载测试中");
        speedExecutor.execute(() -> {
            double down = downloadSpeed();
            if (speedCancelled) {
                finishSpeedTest("已取消", "上传 -- Mbps");
                return;
            }
            if (down < 0) {
                finishSpeedTest("测速失败", "请确认专线已连接后重试");
                return;
            }
            handler.post(() -> {
                speedDownValue.setText(Latency.formatMbps(down));
                speedUpValue.setText("上传测试中…");
            });
            double up = uploadSpeed();
            if (speedCancelled) {
                finishSpeedTest(Latency.formatMbps(down), "上传已取消");
                return;
            }
            finishSpeedTest(Latency.formatMbps(down),
                    up < 0 ? "上传测速失败"
                            : "上传 " + Latency.formatMbps(up));
        });
    }

    private void finishSpeedTest(String downText, String upText) {
        speedTesting = false;
        handler.post(() -> {
            if (speedButton != null) {
                speedButton.setText("一键测速");
                speedDownValue.setText(downText);
                speedUpValue.setText(upText);
            }
        });
    }

    private void cancelSpeedTest() {
        speedCancelled = true;
        HttpURLConnection conn = speedConnection;
        if (conn != null) {
            conn.disconnect();
        }
    }

    /** Cloudflare 下载 25MB，实时回显速度，返回 bytes/s（失败 -1）。 */
    private double downloadSpeed() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(
                    "https://speed.cloudflare.com/__down?bytes=25000000")
                    .openConnection();
            speedConnection = conn;
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            conn.setUseCaches(false);
            long begin = System.currentTimeMillis();
            long total = 0;
            long lastUi = 0;
            try (InputStream in = conn.getInputStream()) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while (!speedCancelled && (read = in.read(buffer)) >= 0) {
                    total += read;
                    long now = System.currentTimeMillis();
                    if (now - lastUi > 250 && now > begin) {
                        lastUi = now;
                        double bps = total * 1000.0 / (now - begin);
                        handler.post(() -> {
                            if (speedTesting && !speedCancelled) {
                                speedDownValue.setText(Latency.formatMbps(bps));
                                // 极细 sparkline 记录实时速度（Mbps 取整）
                                speedSamples.add(Math.round(bps * 8 / 1_000_000.0));
                                while (speedSamples.size() > Latency.HISTORY_MAX) {
                                    speedSamples.remove(0);
                                }
                                if (speedSparkline != null) {
                                    speedSparkline.setValues(
                                            new java.util.ArrayList<>(speedSamples));
                                }
                            }
                        });
                    }
                }
            }
            long elapsed = Math.max(1, System.currentTimeMillis() - begin);
            return total > 0 ? total * 1000.0 / elapsed : -1;
        } catch (Exception e) {
            return -1;
        } finally {
            speedConnection = null;
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** Cloudflare 上传 10MB POST，实时回显，返回 bytes/s（失败 -1）。 */
    private double uploadSpeed() {
        HttpURLConnection conn = null;
        final int uploadBytes = 10_000_000;
        try {
            conn = (HttpURLConnection) new URL(
                    "https://speed.cloudflare.com/__up").openConnection();
            speedConnection = conn;
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setFixedLengthStreamingMode(uploadBytes);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            long begin = System.currentTimeMillis();
            long sent = 0;
            long lastUi = 0;
            byte[] chunk = new byte[64 * 1024];
            try (OutputStream out = conn.getOutputStream()) {
                while (!speedCancelled && sent < uploadBytes) {
                    int length = (int) Math.min(chunk.length, uploadBytes - sent);
                    out.write(chunk, 0, length);
                    sent += length;
                    long now = System.currentTimeMillis();
                    if (now - lastUi > 250 && now > begin) {
                        lastUi = now;
                        double bps = sent * 1000.0 / (now - begin);
                        handler.post(() -> {
                            if (speedTesting && !speedCancelled) {
                                speedUpValue.setText(
                                        "上传 " + Latency.formatMbps(bps));
                            }
                        });
                    }
                }
                out.flush();
            }
            int code = conn.getResponseCode();
            long elapsed = Math.max(1, System.currentTimeMillis() - begin);
            return code >= 200 && code < 400 && sent > 0
                    ? sent * 1000.0 / elapsed : -1;
        } catch (Exception e) {
            return -1;
        } finally {
            speedConnection = null;
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    // ---------------------------------------------------------------- 交互

    private void onToggleClicked() {
        int status = ProxyVpnService.status;
        if (status == ProxyVpnService.STATUS_STARTED
                || status == ProxyVpnService.STATUS_STARTING) {
            sendServiceAction(ProxyVpnService.ACTION_STOP);
            refreshStatus();
            return;
        }
        if (savedLink().isEmpty()) {
            showImport(false);
            return;
        }
        Intent prepareIntent = VpnService.prepare(this);
        if (prepareIntent != null) {
            startActivityForResult(prepareIntent, REQUEST_VPN);
        } else {
            startVpnService();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_VPN) {
            if (resultCode == RESULT_OK) {
                startVpnService();
            } else {
                Toast.makeText(this, "未授予 VPN 权限，无法连接",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private void startVpnService() {
        Intent intent = new Intent(this, ProxyVpnService.class);
        intent.setAction(ProxyVpnService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
        refreshStatus();
    }

    private void sendServiceAction(String action) {
        Intent intent = new Intent(this, ProxyVpnService.class);
        intent.setAction(action);
        startService(intent);
    }

    private void switchMode(String mode) {
        if (mode.equals(currentMode())) {
            return;
        }
        prefs().edit().putString(KEY_MODE, mode).apply();
        moveSegmentIndicator(true);
        refreshStatus();
        if (isRunning()
                || ProxyVpnService.status == ProxyVpnService.STATUS_STARTING) {
            sendServiceAction(ProxyVpnService.ACTION_RELOAD);
            Toast.makeText(this, "正在切换模式…", Toast.LENGTH_SHORT).show();
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        }
    }

    // ---------------------------------------------------------------- 状态刷新

    private void refreshStatus() {
        if (showingImport || powerButton == null) {
            return;
        }
        int status = ProxyVpnService.status;
        String message = ProxyVpnService.statusMessage;
        switch (status) {
            case ProxyVpnService.STATUS_STARTED:
                statusView.setText("已连接");
                statusView.setTextColor(Theme.INK);
                powerButton.setState(PowerButtonView.STATE_CONNECTED, "关闭");
                break;
            case ProxyVpnService.STATUS_STARTING:
                statusView.setText(message == null || message.isEmpty()
                        ? "连接中…" : message);
                statusView.setTextColor(Theme.ACCENT);
                powerButton.setState(PowerButtonView.STATE_CONNECTING, "连接中");
                break;
            case ProxyVpnService.STATUS_ERROR:
                statusView.setText("连接出错");
                statusView.setTextColor(Theme.RED);
                powerButton.setState(PowerButtonView.STATE_ERROR, "重试");
                break;
            default:
                statusView.setText("未连接");
                statusView.setTextColor(Theme.INK2);
                powerButton.setState(PowerButtonView.STATE_IDLE, "开启");
                break;
        }

        // 健康胶囊
        int health = ProxyVpnService.healthState;
        String healthMessage = ProxyVpnService.healthMessage;
        switch (health) {
            case ProxyVpnService.HEALTH_OK:
                healthPill.setText((healthMessage.isEmpty()
                        ? "专线正常" : healthMessage));
                healthPill.setTextColor(Theme.SAGE);
                break;
            case ProxyVpnService.HEALTH_PROBING:
                healthPill.setText(healthMessage);
                healthPill.setTextColor(Theme.ACCENT);
                break;
            case ProxyVpnService.HEALTH_RECONNECTING:
                healthPill.setText((healthMessage.isEmpty()
                        ? "自动重连中…" : healthMessage));
                healthPill.setTextColor(Theme.CLAY);
                break;
            default:
                healthPill.setText(status == ProxyVpnService.STATUS_ERROR
                        && message != null && !message.isEmpty()
                        ? message : "健康检查未启动");
                healthPill.setTextColor(Theme.INK3);
                break;
        }

        // 节点信息
        String link = savedLink();
        if (!link.isEmpty()) {
            try {
                NodeConfig.Node node = NodeConfig.parseVlessLink(link);
                statusSubView.setText(node.name + " · "
                        + ("global".equals(currentMode()) ? "全局模式" : "规则模式"));
                String info = node.name + "\n"
                        + node.server + ":" + node.port + " · Reality\n"
                        + "自动重连 " + ProxyVpnService.autoReconnectCount + " 次";
                if (ProxyVpnService.lastProbeLatencyMs >= 0) {
                    info += " · 上次探测 " + ProxyVpnService.lastProbeLatencyMs + " ms";
                }
                nodeInfoView.setText(info);
            } catch (IllegalArgumentException e) {
                statusSubView.setText("节点链接无效，请重新导入");
                nodeInfoView.setText("节点链接无效");
            }
        }
        moveSegmentIndicator(false);
    }

    // ---------------------------------------------------------------- UI 小工具

    private LinearLayout glassCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        // 玻璃三件套：白 5% 半透明渐变 + 1px 内描边 + 顶部高光线
        card.setBackground(new GlassDrawable(dp(24),
                getResources().getDisplayMetrics().density));
        card.setElevation(dp(6));
        return card;
    }

    private TextView eyebrowText(String label) {
        TextView view = text(label, 11, Theme.ACCENT);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setLetterSpacing(0.18f);
        return view;
    }

    private Button primaryButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(15);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(Theme.ACCENT_INK);
        button.setAllCaps(false);
        button.setBackground(pillBackground(Theme.ACCENT, Color.TRANSPARENT));
        button.setPadding(dp(18), dp(12), dp(18), dp(12));
        button.setElevation(dp(4));
        addSpringPress(button);
        return button;
    }

    private Button ghostButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(15);
        button.setTextColor(Theme.INK);
        button.setAllCaps(false);
        button.setBackground(pillBackground(
                Color.argb(15, 255, 255, 255), Theme.LINE_HI));
        button.setPadding(dp(18), dp(12), dp(18), dp(12));
        addSpringPress(button);
        return button;
    }

    private TextView actionChip(String label, View.OnClickListener listener) {
        TextView chip = text(label, 13, Theme.INK2);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(6), dp(11), dp(6), dp(11));
        chip.setBackground(pillBackground(
                Color.argb(13, 255, 255, 255), Theme.LINE));
        chip.setClickable(true);
        chip.setOnClickListener(listener);
        addSpringPress(chip);
        return chip;
    }

    /** 按压 scale .97 + 弹簧回弹（展示馆动效 tokens）。 */
    private void addSpringPress(View view) {
        view.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().scaleX(0.97f).scaleY(0.97f)
                            .setDuration(160).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(320)
                            .setInterpolator(new OvershootInterpolator(2.2f))
                            .start();
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    private GradientDrawable pillBackground(int color, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(999));
        drawable.setColor(color);
        if (strokeColor != Color.TRANSPARENT) {
            drawable.setStroke(dp(1), strokeColor);
        }
        return drawable;
    }

    private GradientDrawable roundedBackground(int color, int strokeColor,
                                               int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(radiusDp));
        drawable.setColor(color);
        drawable.setStroke(dp(1), strokeColor);
        return drawable;
    }

    private TextView text(String value, float sizeSp, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        return view;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams weightedCardParams(int left, int right) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        params.leftMargin = left;
        params.rightMargin = right;
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private boolean isRunning() {
        return ProxyVpnService.status == ProxyVpnService.STATUS_STARTED;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private String savedLink() {
        String link = prefs().getString(KEY_LINK, "");
        return link == null ? "" : link;
    }

    private String currentMode() {
        String mode = prefs().getString(KEY_MODE, "rule");
        return mode == null ? "rule" : mode;
    }
}
