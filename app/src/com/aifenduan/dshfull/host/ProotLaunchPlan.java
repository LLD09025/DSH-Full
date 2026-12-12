package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.hostapi.HostHandshakeFiles;
import com.aifenduan.dshfull.json.Json;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * Pure-Java resolver for an installed DSH Full payload and its proot launch spec.
 *
 * <p>The Android wrapper supplies executable proot/loader paths from nativeLibraryDir. This
 * class never assumes filesDir is executable. The payload's Node command is used only inside
 * the proot guest and must come from payload.json runtime.entrypoints.sdk.command.</p>
 */
public final class ProotLaunchPlan {

    public static final class Paths {
        public final File runtimeRoot;
        public final File prootExecutable;
        public final File prootLoader;
        public final File appTmp;
        public final File dshHome;
        public final File workspace;

        public Paths(File runtimeRoot, File prootExecutable, File prootLoader,
                     File appTmp, File dshHome, File workspace) {
            this.runtimeRoot = requireAbsolute(runtimeRoot, "runtimeRoot");
            this.prootExecutable = requireAbsolute(prootExecutable, "prootExecutable");
            this.prootLoader = requireAbsolute(prootLoader, "prootLoader");
            this.appTmp = requireAbsolute(appTmp, "appTmp");
            this.dshHome = requireAbsolute(dshHome, "dshHome");
            this.workspace = requireAbsolute(workspace, "workspace");
        }

        private static File requireAbsolute(File file, String name) {
            if (file == null || !file.isAbsolute()) {
                throw new IllegalArgumentException(name + " 必须是绝对路径");
            }
            return file;
        }
    }

    private final Paths paths;
    private final File versionDir;
    private final File rootfs;
    private final File payloadJson;
    /** 自定义模型渠道 patch 的 guest 路径（dsh-home 绑定在 /root/.dsh）。 */
    static final String CUSTOM_PROVIDER_GUEST_PATH = "/root/.dsh/custom-provider.patch.yml";

    private final List<String> guestCommand;
    private String workspaceSubdir = "";
    private String permissionMode = "partial";

    private ProotLaunchPlan(Paths paths, File versionDir, File rootfs,
                            File payloadJson, List<String> guestCommand) {
        this.paths = paths;
        this.versionDir = versionDir;
        this.rootfs = rootfs;
        this.payloadJson = payloadJson;
        this.guestCommand = Collections.unmodifiableList(new ArrayList<String>(guestCommand));
    }

    public static ProotLaunchPlan load(Paths paths) throws IOException {
        File runtime = paths.runtimeRoot.getCanonicalFile();
        File versions = new File(runtime, "versions").getCanonicalFile();
        File current = new File(runtime, "current");
        if (!current.exists()) throw new IOException("缺少 runtime/current 指针");
        File selected;
        if (current.isDirectory() || isSymlink(current)) {
            // 兼容旧布局：current 是指向 versions/<version> 的链接
            selected = current.getCanonicalFile();
        } else {
            // 现行布局：RuntimeInstaller 写的 current 是内容为版本号的普通文本指针
            String version = new com.aifenduan.dshfull.runtime.RuntimeLayout(runtime).currentVersion();
            if (version == null) throw new IOException("runtime/current 内容为空");
            File dir = new com.aifenduan.dshfull.runtime.RuntimeLayout(runtime).versionDir(version);
            if (dir == null) throw new IOException("runtime/current 里的版本号不安全：" + version);
            selected = dir.getCanonicalFile();
        }
        if (!inside(versions, selected) || selected.equals(versions)) {
            throw new IOException("runtime/current 必须指向 versions/<version>");
        }
        File rootfs = new File(selected, "rootfs").getCanonicalFile();
        File manifest = new File(selected, "payload.json").getCanonicalFile();
        if (!rootfs.isDirectory()) throw new IOException("缺少 payload rootfs");
        if (!manifest.isFile() || !inside(selected, manifest)) throw new IOException("缺少 payload.json");
        return new ProotLaunchPlan(paths, selected, rootfs, manifest, readSdkCommand(manifest));
    }

    /** 宿主机上的自定义渠道 patch 文件（dsh-home/custom-provider.patch.yml）。 */
    public java.io.File customProviderPatch() {
        return new java.io.File(paths.dshHome, "custom-provider.patch.yml");
    }

    /** 由宿主注入偏好：工作区子目录、权限模式。 */
    public void applyPreferences(String subdir, String mode) {
        this.workspaceSubdir = subdir == null ? "" : subdir;
        // 运行时只接受 read-only | workspace-write | danger-full-access；"default" 会让 sandbox-policy 启动失败
        this.permissionMode = "full".equals(mode) ? "danger-full-access" : "workspace-write";
    }

    public boolean executablesReady() {
        return paths.prootExecutable.isFile() && paths.prootExecutable.canExecute()
                && paths.prootLoader.isFile();
    }

    public String runtimeDir() {
        return versionDir.getAbsolutePath();
    }

    public File payloadJson() {
        return payloadJson;
    }

    public List<String> guestCommand() {
        return guestCommand;
    }

    /** 与引擎同一 proot 前缀，但换成别的 guest 子命令（用于 dsh web）。 */
    public List<String> commandWithGuest(List<String> guestArgs) throws IOException {
        return buildCommand(guestArgs, true);
    }

    /** 同上，但不追加 --patch（dsh web 子命令不接受该参数）。 */
    public List<String> commandWithGuestNoPatch(List<String> guestArgs) throws IOException {
        return buildCommand(guestArgs, false);
    }

    public List<String> command() throws IOException {
        return buildCommand(guestCommand, true);
    }

    private List<String> buildCommand(List<String> guest, boolean withPatch) throws IOException {
        if (!executablesReady()) throw new IOException("nativeLibraryDir 中缺少可执行 proot/loader");
        ensureDirectories();
        ensureGuestDns();
        List<String> out = new ArrayList<String>();
        out.add(paths.prootExecutable.getAbsolutePath());
        out.add("--link2symlink");
        out.add("--kill-on-exit");
        out.add("-0");
        out.add("-r");
        out.add(rootfs.getAbsolutePath());
        bind(out, "/dev");
        bind(out, "/proc");
        bind(out, "/sys");
        bind(out, paths.appTmp.getAbsolutePath() + ":/tmp");
        bind(out, paths.dshHome.getAbsolutePath() + ":/root/.dsh");
        bind(out, paths.workspace.getAbsolutePath() + ":/root/workspace");
        out.add("-w");
        out.add(guestWorkdir());
        // 注意：本机验证过的 Android 版 proot（5.1.107.95）不接受 `--` 分隔符，
        // 传入会报 unknown option 并拒绝启动。guest 命令直接跟在选项之后。
        out.addAll(guest);
        // 自定义中转站：dsh-home 里存在 provider patch 时追加 --patch，让运行时挂上 OpenAI 兼容渠道
        if (withPatch && customProviderPatch().isFile()) {
            out.add("--patch");
            out.add(CUSTOM_PROVIDER_GUEST_PATH);
        }
        return out;
    }

    /**
     * 保证 guest 内能解析域名：rootfs 通常不带 /etc/resolv.conf，
     * 而 proot 不会自动继承宿主的 DNS，缺了它任何 HTTPS 请求都会失败（表现为 llm/retry）。
     */
    private void ensureGuestDns() {
        try {
            java.io.File etc = new java.io.File(rootfs, "etc");
            if (!etc.isDirectory() && !etc.mkdirs()) return;
            java.io.File resolv = new java.io.File(etc, "resolv.conf");
            if (resolv.isFile() && resolv.length() > 0) return;
            String dns = readHostDns();
            java.io.FileOutputStream out = new java.io.FileOutputStream(resolv);
            try {
                out.write(dns.getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
            logLaunch("已写入 guest DNS 配置：" + dns.replace("\n", " "));
        } catch (Throwable error) {
            logLaunch("写 guest DNS 失败：" + error.getMessage());
        }
    }

    private static void logLaunch(String message) {
        try {
            Class.forName("com.aifenduan.dshfull.host.LogFile")
                    .getMethod("write", String.class, String.class).invoke(null, "launch", message);
        } catch (Throwable ignored) {
        }
    }

    /** 读宿主 DNS：优先 /etc/resolv.conf，退化为公共 DNS。 */
    private static String readHostDns() {
        StringBuilder builder = new StringBuilder();
        try {
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream("/etc/resolv.conf"), "UTF-8"));
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("nameserver")) builder.append(trimmed).append('\n');
                }
            } finally {
                reader.close();
            }
        } catch (Throwable ignored) {
        }
        if (builder.length() == 0) {
            // 手机常见 DNS；也能覆盖运营商解析失败的情况
            builder.append("nameserver 8.8.8.8\n");
            builder.append("nameserver 223.5.5.5\n");
        }
        builder.append("options timeout:2 attempts:2\n");
        return builder.toString();
    }

    /** guest 工作目录：工作区根或其子目录（由 App 设置）。 */
    private String guestWorkdir() {
        String sub = workspaceSubdir == null ? "" : workspaceSubdir.trim();
        while (sub.startsWith("/")) sub = sub.substring(1);
        while (sub.endsWith("/")) sub = sub.substring(0, sub.length() - 1);
        return sub.isEmpty() ? "/root/workspace" : "/root/workspace/" + sub;
    }

    public Map<String, String> environment() throws IOException {
        ensureDirectories();
        Map<String, String> env = new LinkedHashMap<String, String>();
        env.put("PROOT_LOADER", paths.prootLoader.getAbsolutePath());
        env.put("PROOT_TMP_DIR", paths.appTmp.getAbsolutePath());
        env.put("PROOT_NO_SECCOMP", "1");
        env.put("HOME", "/root");
        env.put("DSH_HOME", "/root/.dsh");
        env.put("PATH", "/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        env.put("TZ", TimeZone.getDefault().getID());
        env.put("LANG", "zh_CN.UTF-8");
        env.put("LC_ALL", "zh_CN.UTF-8");
        env.put("TERM", "dumb");
        String mode = permissionMode;
        if (!"danger-full-access".equals(mode) && !"workspace-write".equals(mode)
                && !"read-only".equals(mode)) {
            mode = "workspace-write";
        }
        env.put("DSH_PERMISSION_MODE", mode);
        env.put("DSH_RUNTIME_DIR", versionDir.getAbsolutePath());
        // Channel B（host/1）握手文件：proot 把 <filesDir>/dsh-home 绑定到 /root/.dsh，
        // 所以插件在 guest 内写 /root/.dsh/host-handshake.json，Android 侧按同一文件读取。
        env.put("DSH_FULL_HOST_HANDSHAKE", HostHandshakeFiles.GUEST_PATH);
        return env;
    }

    private void ensureDirectories() throws IOException {
        mkdir(paths.appTmp, "App tmp");
        mkdir(paths.dshHome, "DSH home");
        mkdir(paths.workspace, "workspace");
        ensureWorkspaceSubdir();
    }

    /**
     * 工作区子目录必须真实存在，否则 proot 的 -w 指向不存在目录会启动失败。
     */
    private void ensureWorkspaceSubdir() throws IOException {
        String sub = workspaceSubdir == null ? "" : workspaceSubdir.trim();
        while (sub.startsWith("/")) sub = sub.substring(1);
        while (sub.endsWith("/")) sub = sub.substring(0, sub.length() - 1);
        if (sub.isEmpty()) return;
        File dir = new File(paths.workspace, sub);
        mkdir(dir, "工作区子目录");
    }

    private static void mkdir(File dir, String label) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建 " + label + "：" + dir);
        }
    }

    private static void bind(List<String> command, String value) {
        command.add("-b");
        command.add(value);
    }

    private static boolean isSymlink(File file) {
        try {
            return !file.getCanonicalFile().equals(file.getAbsoluteFile());
        } catch (IOException error) {
            return false;
        }
    }

    private static boolean inside(File root, File child) throws IOException {
        String r = root.getCanonicalPath();
        String c = child.getCanonicalPath();
        return c.equals(r) || c.startsWith(r + File.separator);
    }

    private static List<String> readSdkCommand(File manifest) throws IOException {
        Object parsed;
        try {
            parsed = Json.parse(readUtf8(manifest));
        } catch (Json.JsonException error) {
            throw new IOException("payload.json 不是合法 JSON", error);
        }
        Map<String, Object> top = Json.asObject(parsed);
        Map<String, Object> runtime = top == null ? null : Json.asObject(top.get("runtime"));
        Map<String, Object> entrypoints = runtime == null ? null : Json.asObject(runtime.get("entrypoints"));
        Map<String, Object> sdk = entrypoints == null ? null : Json.asObject(entrypoints.get("sdk"));
        List<Object> raw = sdk == null ? null : Json.asArray(sdk.get("command"));
        if (raw == null || raw.isEmpty()) throw new IOException("payload.json 缺少 runtime.entrypoints.sdk.command");
        List<String> command = new ArrayList<String>();
        for (Object value : raw) {
            if (!(value instanceof String) || ((String) value).isEmpty() || ((String) value).indexOf('\0') >= 0) {
                throw new IOException("SDK entrypoint command 必须是非空字符串数组");
            }
            command.add((String) value);
        }
        if (!command.get(0).startsWith("/")) throw new IOException("SDK entrypoint 首项必须是 guest 绝对路径");
        boolean profile = false;
        for (int i = 0; i + 1 < command.size(); i++) {
            if ("--profile".equals(command.get(i)) && "dsh-full".equals(command.get(i + 1))) profile = true;
        }
        if (!profile) throw new IOException("SDK entrypoint 必须运行 --profile dsh-full");
        return command;
    }

    private static String readUtf8(File file) throws IOException {
        InputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int count;
            long total = 0;
            while ((count = in.read(buffer)) >= 0) {
                total += count;
                // 安装清单里含逐文件哈希（数千条），正常是几 MB；上限放宽到 64 MiB
                if (total > 64L * 1024L * 1024L) throw new IOException("payload.json 过大（超过 64 MiB）");
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }
}
