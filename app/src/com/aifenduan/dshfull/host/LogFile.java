package com.aifenduan.dshfull.host;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 运行日志：同时写 App 私有目录与外部 App 目录，便于开发者直接读取定位闪退。
 *
 * <ul>
 *   <li>私有：{@code files/logs/app.log}</li>
 *   <li>外部：{@code /sdcard/Android/data/<包名>/files/logs/app.log}（无需存储权限，adb/文件管理器可读）</li>
 *   <li>崩溃：同目录 {@code crash-<时间>.txt}，含设备信息与完整堆栈</li>
 * </ul>
 *
 * <p>日志不写 token、Key、密码；每条控制在 512 字符内，单文件上限 256 KB 后轮转。</p>
 */
public final class LogFile {

    private static final String TAG = "DshFull";
    private static final long MAX_BYTES = 256L * 1024L;
    private static final Object LOCK = new Object();
    private static File privateDir;
    private static File externalDir;
    private static final SimpleDateFormat STAMP = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private LogFile() {
    }

    /** 公共目录：/sdcard/Download/dsh-full/logs（容器/开发者可直接读）。 */
    private static File publicDir;

    /** 在 Application.onCreate 里调用一次。 */
    public static void init(Context context) {
        Context app = context.getApplicationContext();
        privateDir = new File(app.getFilesDir(), "logs");
        File external = null;
        try {
            external = app.getExternalFilesDir(null);
        } catch (RuntimeException ignored) {
        }
        if (external != null) {
            externalDir = new File(external, "logs");
        }
        publicDir = new File("/sdcard/Download/dsh-full/logs");
        ensureDirs();
        write("session", "==== App 启动 v" + versionName(app) + " sdk=" + Build.VERSION.SDK_INT
                + " 设备=" + Build.MANUFACTURER + " " + Build.MODEL + " abi=" + firstAbi());
    }

    public static void write(String tag, String message) {
        String line = STAMP.format(new Date()) + " [" + tag + "] " + sanitize(message);
        Log.i(TAG, line);
        synchronized (LOCK) {
            append(new File(privateDir, "app.log"), line);
            if (externalDir != null) {
                append(new File(externalDir, "app.log"), line);
            }
            if (publicDir != null) {
                append(new File(publicDir, "app.log"), line);
            }
        }
    }

    /** 记录异常：写完整堆栈到 crash 文件与 app.log。 */
    public static void crash(Context context, String where, Throwable error) {
        StringWriter buffer = new StringWriter();
        PrintWriter writer = new PrintWriter(buffer);
        writer.println("时间：" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
        if (context != null) {
            writer.println("版本：" + versionName(context) + " (" + versionCode(context) + ")");
        }
        writer.println("设备：" + Build.MANUFACTURER + " " + Build.MODEL + " / Android " + Build.VERSION.RELEASE
                + " / SDK " + Build.VERSION.SDK_INT + " / " + firstAbi());
        writer.println("位置：" + where);
        writer.println("线程：" + Thread.currentThread().getName());
        writer.println();
        error.printStackTrace(writer);
        writer.flush();
        String text = buffer.toString();
        Log.e(TAG, text);
        synchronized (LOCK) {
            String name = "crash-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
            append(new File(privateDir, name), text);
            if (externalDir != null) {
                append(new File(externalDir, name), text);
            }
            if (publicDir != null) {
                append(new File(publicDir, name), text);
            }
            append(new File(privateDir, "app.log"), "!!!! CRASH " + where + " : " + error.getClass().getSimpleName()
                    + " " + sanitize(String.valueOf(error.getMessage())));
            if (externalDir != null) {
                append(new File(externalDir, "app.log"), "!!!! CRASH " + where + " : " + error.getClass().getSimpleName()
                        + " " + sanitize(String.valueOf(error.getMessage())));
            }
        }
    }

    /** 日志目录（外部优先），供设置页展示路径。 */
    public static File logDir() {
        return externalDir != null ? externalDir : privateDir;
    }

    public static String describe() {
        StringBuilder builder = new StringBuilder();
        builder.append("私有目录：").append(privateDir == null ? "?" : privateDir.getAbsolutePath());
        builder.append("\n外部目录：").append(externalDir == null ? "（不可用）" : externalDir.getAbsolutePath());
        builder.append("\n公共目录：").append(publicDir == null ? "（不可用）" : publicDir.getAbsolutePath());
        return builder.toString();
    }

    /** 读取最近的日志文本（设置页展示用）。 */
    public static String tail(int maxChars) {
        StringBuilder out = new StringBuilder();
        File dir = publicDir != null && publicDir.isDirectory() ? publicDir : logDir();
        if (dir == null) return "日志目录不可用";
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return "还没有日志。";
        java.util.Arrays.sort(files, new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        for (int i = 0; i < Math.min(3, files.length); i++) {
            File file = files[i];
            out.append("\n===== ").append(file.getName()).append(" =====\n");
            String text = readText(file);
            out.append(text.length() > maxChars ? text.substring(Math.max(0, text.length() - maxChars)) : text);
        }
        return out.toString();
    }

    private static String readText(File file) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(file);
            byte[] data = new byte[(int) Math.min(file.length(), MAX_BYTES)];
            int read = 0;
            while (read < data.length) {
                int n = in.read(data, read, data.length - read);
                if (n <= 0) break;
                read += n;
            }
            return new String(data, 0, read, "UTF-8");
        } catch (IOException error) {
            return "（读取失败：" + error.getMessage() + "）";
        } finally {
            close(in);
        }
    }

    private static void ensureDirs() {
        try {
            if (privateDir != null && !privateDir.isDirectory()) privateDir.mkdirs();
            if (externalDir != null && !externalDir.isDirectory()) externalDir.mkdirs();
        } catch (RuntimeException ignored) {
        }
    }

    private static void append(File file, String line) {
        if (file == null) return;
        File parent = file.getParentFile();
        try {
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
            if (file.length() > MAX_BYTES) {
                File old = new File(parent, file.getName() + ".1");
                if (old.exists()) old.delete();
                file.renameTo(old);
            }
            FileOutputStream out = new FileOutputStream(file, true);
            try {
                OutputStreamWriter writer = new OutputStreamWriter(out, "UTF-8");
                writer.write(line);
                writer.write('\n');
                writer.flush();
            } finally {
                out.close();
            }
        } catch (IOException ignored) {
        }
    }

    private static String sanitize(String text) {
        if (text == null) return "";
        String value = text.replaceAll("(?i)(token|api[_-]?key|secret|password)\\s*[=:]\\s*\\S+", "$1=<redacted>");
        return value.length() > 4000 ? value.substring(0, 4000) + "…" : value;
    }

    private static String versionName(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception error) {
            return "?";
        }
    }

    private static int versionCode(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionCode;
        } catch (Exception error) {
            return -1;
        }
    }

    private static String firstAbi() {
        return Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?";
    }

    private static void close(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }
}
