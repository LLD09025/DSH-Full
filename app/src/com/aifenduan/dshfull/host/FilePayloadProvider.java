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

    /** 供启动诊断读取：自定义渠道 patch 文件。 */
    public File customProviderPatchFile() {
        try {
            return requirePlan().customProviderPatch();
        } catch (IOException error) {
            return new File(paths.dshHome, "custom-provider.patch.yml");
        }
    }

    /** Web UI 启动命令：与引擎同一 proot/rootfs，只把 guest 子命令换成 dsh web。 */
    public java.util.List<String> webCommand() throws IOException {
        ProotLaunchPlan loaded = requirePlan();
        java.util.List<String> guest = loaded.guestCommand();
        if (guest.isEmpty()) throw new IOException("guest 命令为空");
        String node = guest.get(0);
        String bin = guest.size() > 1 ? guest.get(1) : "";
        java.util.List<String> webArgs = new java.util.ArrayList<String>();
        webArgs.add(node);
        webArgs.add(bin);
        webArgs.add("web");
        webArgs.add("--no-open");
        webArgs.add("--port");
        webArgs.add("0");
        webArgs.add("--host");
        webArgs.add("127.0.0.1");
        return loaded.commandWithGuestNoPatch(webArgs);
    }

    /** dsh-home 目录（写 provider patch 用）。 */
    public java.io.File dshHomeDir() {
        return paths.dshHome;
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
                int fixed = 0;
                for (File entry : entries) {
                    if (entry.isFile() && !entry.canExecute() && entry.setExecutable(true, false)) {
                        fixed++;
                    }
                }
                if (fixed > 0) {
                    LogFile.write("runtime", "已补执行位 " + fixed + " 个（rootfs/bin）");
                }
            }
        } catch (Exception error) {
            LogFile.write("runtime", "补执行位失败：" + error.getMessage());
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
