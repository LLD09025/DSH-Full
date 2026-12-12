package com.aifenduan.dshfull.host;

import android.app.Application;
import android.content.SharedPreferences;

import com.aifenduan.dshfull.hostapi.HostApiClient;
import com.aifenduan.dshfull.hostapi.HostHandshakeFiles;
import com.aifenduan.dshfull.runtime.ProcessLauncher;
import com.aifenduan.dshfull.runtime.RuntimeManager;
import com.aifenduan.dshfull.phone.PhoneBridge;

import java.io.File;

/**
 * 宿主 Application：持有唯一的 {@link RuntimeManager}。
 *
 * <p>运行时 payload 与 DSH Go 无关：它来自本产品自己的「DSH Full 运行时包」，
 * 落在 App 私有目录 {@code files/runtime}。骨架不打包 500MB 运行时，也不会
 * 去启动或跳转 DSH Go。</p>
 */
public class DshApp extends Application {

    private static final String PREFS = "dsh_full";
    private static final String KEY_PROVIDER = "provider";
    private static final String KEY_MODEL = "model";
    private static final String KEY_CWD = "cwd";
    private static final String KEY_ACTIVE_SESSION = "active_session_id";
    private static final String KEY_PENDING_INPUT = "pending_input";

    private RuntimeManager runtime;
    private HostApiClient hostClient;
    private PhoneBridge phoneBridge;

    @Override
    public void onCreate() {
        super.onCreate();
        LogFile.init(this);
        installCrashLog();
        try {
                    ProcessLauncher launcher = new AndroidProcessLauncher();
            FilePayloadProvider payload = new FilePayloadProvider(this);
            runtime = new RuntimeManager(payload, launcher);
            runtime.refresh();
            try {
                HostPluginSync.sync(this);
            } catch (RuntimeException error) {
                android.util.Log.w("DshFull", "host 插件同步失败", error);
            }
            installStateLogger();
        // 应用冷启动就开始预热 Web UI，用户点开时通常已就绪
        try {
            WebUiHolder.warm(this);
        } catch (Throwable ignored) {
        }
        checkUpdateInBackground();
        LogFile.write("credentials", CredentialsFile.diagnose(new File(getFilesDir(), "dsh-home"))
                .replace("\n", " | "));
        startHostChannel();
            startPhoneBridge();
        } catch (Throwable error) {
            // 启动期任何异常都不让 App 直接闪退；记录后继续（页面会显示不可用状态）
            LogFile.crash(this, "DshApp.onCreate", error);
            android.util.Log.e("DshFull", "startup failed", error);
            writeStartupFailure(error);
        }
    }

    /**
     * 手机操控通道：本机 127.0.0.1 随机端口 + 随机 token，握手文件写进 dsh-home，
     * 由运行时里的 host 插件读取后代理 phone/* 方法。无障碍没开时调用会返回不可用。
     */
    private void startPhoneBridge() {
        try {
            phoneBridge = new PhoneBridge(this);
            phoneBridge.start();
        } catch (RuntimeException error) {
            android.util.Log.w("DshFull", "手机操控通道启动失败", error);
        }
    }

    /**
     * 把未捕获异常落盘到 files/crash.log（只在 App 私有目录，不上传），
     * 便于用户在真机上复现闪退后由诊断页或开发者读出原因。
     */
    private void installCrashLog() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    File file = new File(getFilesDir(), "crash.log");
                    java.io.FileOutputStream out = new java.io.FileOutputStream(file, true);
                    try {
                        java.io.PrintWriter writer = new java.io.PrintWriter(new java.io.OutputStreamWriter(out, "UTF-8"));
                        writer.println("==== " + new java.util.Date() + " thread=" + thread.getName());
                        error.printStackTrace(writer);
                        writer.println();
                        writer.flush();
                    } finally {
                        out.close();
                    }
                } catch (Throwable ignored) {
                }
                LogFile.crash(getApplicationContext(), "uncaught:" + thread.getName(), error);
                if (previous != null) previous.uncaughtException(thread, error);
            }
        });
    }

    private void writeStartupFailure(Throwable error) {
        try {
            java.io.File file = new java.io.File(getFilesDir(), "crash.log");
            java.io.FileOutputStream out = new java.io.FileOutputStream(file, true);
            try {
                java.io.PrintWriter writer = new java.io.PrintWriter(new java.io.OutputStreamWriter(out, "UTF-8"));
                writer.println("==== " + new java.util.Date() + " startup failed");
                error.printStackTrace(writer);
                writer.println();
                writer.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 开机自启 / 进 App 自动启动引擎（默认开）。 */
    public boolean autoStartEnabled() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("auto_start", true);
    }

    public void setAutoStartEnabled(boolean enabled) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("auto_start", enabled).apply();
    }

    /**
     * 进 App 时自动启动引擎：运行时已安装、未在运行、且有凭据时才做，避免无 Key 空转。
     */
    public void autoStartEngineIfPossible() {

        try {
            if (!autoStartEnabled()) return;
            if (runtime.state() == RuntimeManager.State.NOT_INSTALLED) return;
            RuntimeManager.State state = runtime.state();
            if (state == RuntimeManager.State.READY || state == RuntimeManager.State.STARTING) return;
            RuntimeManager.LaunchOptions options = launchOptions();
            String provider = options.provider == null ? "" : options.provider;
            if (provider.isEmpty()) return;
            String ref = KeyActivity.refNameFor(provider);
            if (!CredentialsFile.hasRef(new File(getFilesDir(), "dsh-home"), ref)) {
                LogFile.write("autostart", "没有凭据，跳过自动启动（" + ref + "）");
                return;
            }
            String cwd = guestWorkspacePath();
            LogFile.write("autostart", "进入 App，自动启动引擎：" + provider + "/" + options.model);
            runtime.start(new RuntimeManager.LaunchOptions(provider, options.model, cwd));
        } catch (Throwable error) {
            LogFile.write("autostart", "自动启动失败：" + error.getMessage());
        }
    }

    /** 权限模式：full=完全权限（工具自动放行），partial=部分权限（每次弹审批）。 */
    public String permissionMode() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString("permission_mode", "partial");
    }

    public void setPermissionMode(String mode) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("permission_mode", "full".equals(mode) ? "full" : "partial").apply();
    }

    public boolean isFullAccess() {
        return "full".equals(permissionMode());
    }

    /** 工作区子目录（相对 files/workspace，空=工作区根）。 */
    public String workspaceSubdir() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString("workspace_subdir", "");
    }

    public void setWorkspaceSubdir(String subdir) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("workspace_subdir", subdir == null ? "" : subdir.trim()).apply();
    }

    /** 引擎状态变化写日志，真机排障时能直接看到走到哪一步。 */
    private void installStateLogger() {
        try {
            runtime.addListener(new RuntimeManager.Listener() {
                @Override
                public void onStateChanged(RuntimeManager.State state, String detail) {
                    LogFile.write("engine", state.wire() + (detail == null ? "" : " · " + detail));
                }
            });
        } catch (Throwable error) {
            LogFile.write("engine", "状态监听安装失败：" + error.getMessage());
        }
    }

    /** 当前工作区在 guest 内的路径（/root/workspace 或其子目录）。 */
    public String guestWorkspacePath() {
        String sub = workspaceSubdir();
        if (sub == null || sub.trim().isEmpty()) {
            return "/root/workspace";
        }
        String clean = sub.trim();
        while (clean.startsWith("/")) clean = clean.substring(1);
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        return clean.isEmpty() ? "/root/workspace" : "/root/workspace/" + clean;
    }

    /** 启动时静默检查更新：只写日志，不弹窗打扰；用户可在设置里手动检查。 */
    private void checkUpdateInBackground() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int code = 0;
                    String version = "0.0.0";
                    try {
                        android.content.pm.PackageInfo info = getPackageManager()
                                .getPackageInfo(getPackageName(), 0);
                        code = info.versionCode;
                        version = info.versionName;
                    } catch (Exception ignored) {
                    }
                    UpdateChecker.Result result = UpdateChecker.check(code, version);
                    LogFile.write("update", "启动检查：" + result.describe().replace("\n", " "));
                } catch (Throwable ignored) {
                }
            }
        }, "update-check-startup").start();
    }

    public RuntimeManager runtime() {
        return runtime;
    }

    /**
     * 第二通道（Host API host/1）：读 App 私有 handshake 文件连接 127.0.0.1。
     *
     * <p>连接是后台重试的；页面通过 {@link HostApiProvider} 看到"就绪/未就绪"，
     * 未就绪时显示 unavailable 而不是假数据。handshake 由 host 插件在运行时里原子写出。</p>
     */
    private void startHostChannel() {
        try {
            File handshake = HostHandshakeFiles.defaultFile(getFilesDir());
            final HostApiClient client = new HostApiClient(HostApiClient.fileProvider(handshake));
            hostClient = client;
            // 始终把适配器装进去：isReady() 是实时的，断线后页面自然回到 unavailable 文案
            HostApiProvider.install(new HostApiClientAdapter(client));
            client.start();
        } catch (RuntimeException error) {
            HostApiProvider.install(new HostApiProvider.UnavailableHostApi(
                    "Host 通道初始化失败：" + error.getMessage()));
        }
    }

    /** 供诊断/设置页使用；未初始化时为 null。 */
    public HostApiClient hostClient() {
        return hostClient;
    }

    /**
     * 读取启动参数。provider/model 为空时返回 null 字段，由运行时返回明确错误；
     * 骨架不假装已经配置好模型。
     */
    public RuntimeManager.LaunchOptions launchOptions() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String provider = prefs.getString(KEY_PROVIDER, "");
        String model = prefs.getString(KEY_MODEL, "");
        String cwd = prefs.getString(KEY_CWD, "");
        if (cwd.isEmpty() || cwd.startsWith("/data/") || cwd.startsWith("/sdcard")) {
            // 运行时在 proot guest 里跑：宿主机路径对它不存在。
            // files/workspace 被绑定到 guest 的 /root/workspace（有子目录时拼到后面）。
            cwd = guestWorkspacePath();
        }
        RuntimeManager.LaunchOptions options = new RuntimeManager.LaunchOptions(
                provider.isEmpty() ? null : provider,
                model.isEmpty() ? null : model,
                cwd);
        return options;
    }

    /** 会话页选中的当前会话（Host liveSessions.create 的 id）；空串表示用运行时默认会话。 */
    public String activeSessionId() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_ACTIVE_SESSION, "");
    }

    public void setActiveSessionId(String id) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_ACTIVE_SESSION, id == null ? "" : id).apply();
    }

    /** 工具与命令页点命令后，把 "/name " 暂存给对话页填入输入框。 */
    public void setPendingInput(String text) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_PENDING_INPUT, text == null ? "" : text).apply();
    }

    /** 取出并清空待填入内容；没有时返回空串。 */
    public String consumePendingInput() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String text = prefs.getString(KEY_PENDING_INPUT, "");
        if (!text.isEmpty()) {
            prefs.edit().remove(KEY_PENDING_INPUT).apply();
        }
        return text;
    }

    /** 骨架期给调试用的配置入口；后续由设置页替换。 */
    public void saveLaunchDefaults(String provider, String model, String cwd) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_PROVIDER, provider == null ? "" : provider)
                .putString(KEY_MODEL, model == null ? "" : model)
                .putString(KEY_CWD, cwd == null ? "" : cwd)
                .apply();
    }
}
