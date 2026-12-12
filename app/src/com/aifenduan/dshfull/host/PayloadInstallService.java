package com.aifenduan.dshfull.host;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.runtime.RuntimeLayout;
import com.aifenduan.dshfull.runtime.RuntimeManager;

import java.io.File;

/**
 * 后台安装运行时：把 APK 内置的运行时包释放并原子安装。
 *
 * <p>跑在前台服务里，用户可以直接退出 App 或切到别的应用，进度在通知栏里看。
 * 安装完成后写持久状态，下次打开 App 直接可用。</p>
 *
 * <p>失败会把原因写进通知与广播，不重试、不假装成功。</p>
 */
public class PayloadInstallService extends Service {

    public static final String ACTION_PROGRESS = "com.aifenduan.dshfull.action.PAYLOAD_PROGRESS";
    public static final String EXTRA_STAGE = "stage";
    public static final String EXTRA_PERCENT = "percent";
    public static final String EXTRA_DETAIL = "detail";
    public static final String EXTRA_DONE = "done";
    public static final String EXTRA_ERROR = "error";

    private static final String CHANNEL_ID = "dsh_payload_install";
    private static final int NOTIFICATION_ID = 2001;

    /** 供页面读取的最近一次安装状态（服务被杀也不会伪造进度）。 */
    private static volatile String lastStage = "";
    private static volatile int lastPercent = 0;
    private static volatile String lastDetail = "";
    private static volatile boolean finished = false;
    private static volatile String lastError = null;

    public static String stageText() {
        return lastStage;
    }

    public static int percent() {
        return lastPercent;
    }

    public static String detailText() {
        return lastDetail;
    }

    public static boolean isFinished() {
        return finished;
    }

    public static String error() {
        return lastError;
    }

    /** 清空上一次的进度/错误，避免旧失败状态影响到新的安装尝试。 */
    public static void resetState() {
        synchronized (PayloadInstallService.class) {
            finished = false;
            lastError = null;
            lastDetail = null;
            lastStage = null;
            lastPercent = 0;
        }
    }

    public static void start(Context context) {
        Intent intent = new Intent(context, PayloadInstallService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIFICATION_ID, buildNotification("准备安装运行时", 0, "正在检查内置运行时包"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!finished && lastPercent == 0) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    install();
                }
            }, "payload-install").start();
        }
        return START_NOT_STICKY;
    }

    /** 清理上次中断留下的临时目录，避免白占几百 MB。 */
    private void cleanupStaleWork(File runtimeRoot) {
        try {
            new com.aifenduan.dshfull.runtime.RuntimeInstaller(runtimeRoot,
                    android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "arm64-v8a",
                    android.os.Build.VERSION.SDK_INT).cleanupStale();
        } catch (Throwable error) {
            LogFile.write("install", "cleanupStale 失败：" + error.getMessage());
        }
        File cache = getCacheDir();
        File[] entries = cache == null ? null : cache.listFiles();
        if (entries != null) {
            for (File entry : entries) {
                String name = entry.getName();
                if (name.startsWith("import-")) {
                    deleteTree(entry);
                }
            }
        }
        RuntimeLayout layout = new RuntimeLayout(runtimeRoot);
        File versions = layout.versionsDir();
        File[] versionEntries = versions == null ? null : versions.listFiles();
        if (versionEntries != null) {
            for (File entry : versionEntries) {
                if (entry.getName().startsWith(".staging-") || entry.getName().startsWith(".tmp-")
                        || entry.getName().startsWith(".broken-")) {
                    deleteTree(entry);
                }
            }
        }
    }

    private void deleteTree(File target) {
        if (target == null || !target.exists()) return;
        File[] children = target.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        if (target.delete()) {
            LogFile.write("install", "清理残留：" + target.getName());
        }
    }

    private void install() {
        File runtimeRoot = new File(getFilesDir(), "runtime");
        cleanupStaleWork(runtimeRoot);
        File versionDir = null;
        try {
            if (!BundledRuntime.isBundled(this)) {
                throw new IllegalStateException("APK 里没有内置运行时包");
            }
            report("释放内置运行时", 1, "从 APK 解出运行时包");
            File staged = BundledRuntime.stage(PayloadInstallService.this, new BundledRuntime.Progress() {
                @Override
                public void report(final String stage, final int percent, final String detail) {
                    // 必须显式写成外部类方法，否则会递归调用自己 → StackOverflowError
                    PayloadInstallService.this.report(stage, Math.max(1, percent), detail);
                }
            });
            PayloadPackageInstaller installer = new PayloadPackageInstaller(
                    runtimeRoot,
                    android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "arm64-v8a",
                    android.os.Build.VERSION.SDK_INT,
                    getCacheDir());
            PayloadPackageInstaller.ImportResult result = installer.importPackage(staged,
                    new PayloadPackageInstaller.Progress() {
                        @Override
                        public void report(String stage, int percent, String detail) {
                            PayloadInstallService.this.report(stage, percent, detail);
                        }
                    });
            versionDir = result.versionDir;
            HostPluginSync.sync(this);
            ((DshApp) getApplication()).runtime().refresh();
            finished = true;
            lastError = null;
            report("安装完成", 100, result.version + " · " + result.filesExtracted + " 个文件");
            notifyDone("运行时已安装", result.version + " 可以直接使用");
            broadcast(true, null);
        } catch (final Throwable error) {
            finished = true;
            lastError = describe(error);
            report("安装失败", 100, lastError);
            notifyDone("运行时安装失败", lastError);
            broadcast(true, lastError);
        } finally {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } catch (RuntimeException ignored) {
            }
            stopSelf();
        }
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isEmpty()) {
            message = error.getClass().getSimpleName();
        }
        return message;
    }

    private void report(String stage, int percent, String detail) {
        LogFile.write("install", percent + "% " + stage + (detail == null ? "" : " · " + detail));
        lastStage = stage == null ? "" : stage;
        lastPercent = Math.max(0, Math.min(100, percent));
        lastDetail = detail == null ? "" : detail;
        try {
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(NOTIFICATION_ID, buildNotification(lastStage, lastPercent, lastDetail));
            }
        } catch (RuntimeException ignored) {
        }
        broadcast(false, null);
    }

    private void broadcast(boolean done, String error) {
        try {
            Intent intent = new Intent(ACTION_PROGRESS);
            intent.setPackage(getPackageName());
            intent.putExtra(EXTRA_STAGE, lastStage);
            intent.putExtra(EXTRA_PERCENT, lastPercent);
            intent.putExtra(EXTRA_DETAIL, lastDetail);
            intent.putExtra(EXTRA_DONE, done);
            intent.putExtra(EXTRA_ERROR, error);
            sendBroadcast(intent);
        } catch (RuntimeException ignored) {
        }
    }

    private void notifyDone(String title, String text) {
        try {
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(NOTIFICATION_ID, buildDoneNotification(title, text));
            }
        } catch (RuntimeException ignored) {
        }
    }

    private Notification buildNotification(String stage, int percent, String detail) {
        Notification.Builder builder = baseBuilder(stage, detail);
        builder.setProgress(100, percent, percent <= 0);
        builder.setOngoing(true);
        return builder.build();
    }

    private Notification buildDoneNotification(String title, String text) {
        Notification.Builder builder = baseBuilder(title, text);
        builder.setOngoing(false);
        builder.setAutoCancel(true);
        return builder.build();
    }

    private Notification.Builder baseBuilder(String title, String text) {
        Intent launch = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pending = PendingIntent.getActivity(this, 1, launch, flags);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("DSH 完整版 · " + title)
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setContentIntent(pending);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, "运行时安装", NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("首次安装运行时包的进度");
                channel.setShowBadge(false);
                manager.createNotificationChannel(channel);
            }
        }
    }
}
