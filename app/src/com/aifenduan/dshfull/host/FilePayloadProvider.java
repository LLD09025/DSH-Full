package com.aifenduan.dshfull.host;

import android.content.Context;
import android.content.pm.ApplicationInfo;

import com.aifenduan.dshfull.runtime.PayloadProvider;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolves the installed DSH Full payload and launches it through packaged native proot.
 * Executables come from nativeLibraryDir; filesDir is data-only.
 */
public final class FilePayloadProvider implements PayloadProvider {

    private final ProotLaunchPlan.Paths paths;
    private final android.content.Context appContext;
    private final File libDir;
    private volatile ProotLaunchPlan plan;

    public FilePayloadProvider(Context context) {
        Context app = context.getApplicationContext();
        File files = app.getFilesDir();
        ApplicationInfo info = app.getApplicationInfo();
        File nativeLib = new File(info.nativeLibraryDir);
        this.appContext = app;
        this.paths = new ProotLaunchPlan.Paths(
                new File(files, "runtime"),
                new File(nativeLib, "libdsh_proot.so"),
                new File(nativeLib, "libdsh_loader.so"),
                new File(app.getCacheDir(), "proot-tmp"),
                new File(files, "dsh-home"),
                new File(files, "workspace"));
        this.libDir = NativeLibs.ensure(app);
    }

    /** Pure-Java/test constructor with explicit paths. */
    FilePayloadProvider(ProotLaunchPlan.Paths paths) {
        this.appContext = null;
        this.paths = paths;
        this.libDir = null;
    }

    @Override
    public boolean isInstalled() {
        try {
            ProotLaunchPlan loaded = ProotLaunchPlan.load(paths);
            this.plan = loaded;
            // 运行时是否装好只取决于 payload（rootfs + payload.json + current 指针）；
            // 启动器（proot/loader）缺失是另一个问题，在启动时如实报错，不再误报"未安装"。
            if (!loaded.executablesReady()) {
                LogFile.write("runtime", "运行时已安装，但启动器缺失（nativeLibraryDir 里没有 proot/loader）");
            }
            return true;
        } catch (IOException error) {
            this.plan = null;
            LogFile.write("runtime", "运行时未安装：" + error.getMessage());
            return false;
        }
    }

    @Override
    public String runtimeDir() {
        try {
            return requirePlan().runtimeDir();
        } catch (IOException error) {
            return paths.runtimeRoot.getAbsolutePath();
        }
    }

    /** 启动前自愈：node 等关键可执行文件没有执行位时补上（安装后权限可能被系统改动）。 */
    private void ensureExecutables() {
        try {
            String runtimeDir = requirePlan().runtimeDir();
            File node = new File(runtimeDir, "rootfs/opt/node/bin/node");
            if (node.isFile() && !node.canExecute()) {
                if (node.setExecutable(true, false)) {
                    LogFile.write("runtime", "已给 node 补执行位");
                }
            }
            File binDir = new File(runtimeDir, "rootfs/bin");
            File[] entries = binDir.listFiles();
            if (entries != null) {
                for (File entry : entries) {
                    if (entry.isFile() && !entry.canExecute()) entry.setExecutable(true, false);
                }
            }
        } catch (IOException ignored) {
        }
    }

    @Override
    public List<String> launchCommand() {
        try {
            ensureExecutables();
            return requirePlan().command();
        } catch (IOException error) {
            throw new IllegalStateException("运行时启动命令不可用：" + error.getMessage(), error);
        }
    }

    @Override
    public Map<String, String> environment() {
        try {
            Map<String, String> env = new LinkedHashMap<String, String>(requirePlan().environment());
            if (libDir != null) {
                String previous = env.get("LD_LIBRARY_PATH");
                String value = libDir.getAbsolutePath();
                env.put("LD_LIBRARY_PATH", previous == null || previous.isEmpty() ? value : value + ":" + previous);
            }
            return env;
        } catch (IOException error) {
            throw new IllegalStateException("运行时环境不可用：" + error.getMessage(), error);
        }
    }

    private ProotLaunchPlan requirePlan() throws IOException {
        ProotLaunchPlan current = plan;
        if (current != null) return current;
        current = ProotLaunchPlan.load(paths);
        if (appContext instanceof DshApp) {
            DshApp app = (DshApp) appContext;
            current.applyPreferences(app.workspaceSubdir(), app.permissionMode());
        }
        plan = current;
        return current;
    }
}
