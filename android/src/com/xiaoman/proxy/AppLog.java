package com.xiaoman.proxy;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 应用日志落盘到私有目录 files/logs/app.log（sing-box 内核日志另由配置
 * log.output 写到同目录 sing-box.log）。单文件上限 512KB，超了截断重写。
 * 只记状态/错误，不记节点链接与参数。
 */
public final class AppLog {

    private static final String TAG = "XiaomanProxy";
    private static final long MAX_BYTES = 512 * 1024L;
    private static File logFile;

    private AppLog() {
    }

    public static synchronized void init(Context context) {
        if (logFile != null) {
            return;
        }
        File dir = new File(context.getFilesDir(), "logs");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        logFile = new File(dir, "app.log");
    }

    public static synchronized File logDir(Context context) {
        File dir = new File(context.getFilesDir(), "logs");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    public static File singBoxLogFile(Context context) {
        return new File(logDir(context), "sing-box.log");
    }

    public static void i(String message) {
        Log.i(TAG, message);
        append("I", message);
    }

    public static void w(String message) {
        Log.w(TAG, message);
        append("W", message);
    }

    public static void e(String message, Throwable error) {
        Log.e(TAG, message, error);
        append("E", message + (error == null ? ""
                : "：" + error.getClass().getSimpleName()
                + " " + String.valueOf(error.getMessage())));
    }

    private static synchronized void append(String level, String message) {
        if (logFile == null) {
            return;
        }
        try {
            if (logFile.length() > MAX_BYTES) {
                // 保留后半段
                String tail = readTail(logFile, (int) (MAX_BYTES / 2));
                try (FileWriter writer = new FileWriter(logFile, false)) {
                    writer.write(tail);
                }
            }
            String time = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT)
                    .format(new Date());
            try (FileWriter writer = new FileWriter(logFile, true)) {
                writer.write(time + " " + level + " " + message + "\n");
            }
        } catch (Exception ignored) {
            // 日志失败不能影响主流程
        }
    }

    /** 读文件尾部最多 maxBytes 字节（供界面查看/复制）。 */
    public static String readTail(File file, int maxBytes) {
        if (file == null || !file.exists()) {
            return "（暂无日志）";
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long start = Math.max(0, length - maxBytes);
            raf.seek(start);
            byte[] buffer = new byte[(int) (length - start)];
            raf.readFully(buffer);
            String text = new String(buffer, "UTF-8");
            if (start > 0) {
                int nl = text.indexOf('\n');
                if (nl >= 0) {
                    text = text.substring(nl + 1);
                }
            }
            return text.isEmpty() ? "（暂无日志）" : text;
        } catch (Exception e) {
            return "（读取日志失败：" + e.getMessage() + "）";
        }
    }
}
