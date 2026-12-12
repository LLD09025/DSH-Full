package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.TestSupport;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class ProotLaunchPlanTest {

    private ProotLaunchPlanTest() {}

    /** 回归：current 是普通文本指针（RuntimeInstaller 的现行写法）时必须能加载。 */
    private static void textPointerIsAccepted() throws Exception {
        Fixture fx = new Fixture("text-pointer");
        try {
            fx.install("1.2.3", sdkManifest(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "--profile", "dsh-full")));
            File current = new File(fx.runtime, "current");
            if (current.exists()) {
                current.delete();
            }
            FileOutputStream out = new FileOutputStream(current);
            try {
                out.write("1.2.3\n".getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
            ProotLaunchPlan plan = ProotLaunchPlan.load(fx.paths);
            TestSupport.eq(fx.version("1.2.3").getCanonicalPath(), plan.runtimeDir(), "文本指针可加载");
        } finally {
            fx.close();
        }
    }

    /** 回归：存在自定义渠道 patch 时命令必须带 --patch。 */
    private static void customProviderPatchIsPassed() throws Exception {
        Fixture fx = new Fixture("custom-provider");
        try {
            fx.install("1.2.3", sdkManifest(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "--profile", "dsh-full")));
            fx.home.mkdirs();
            write(new File(fx.home, "custom-provider.patch.yml"), "providers: {}");
            List<String> command = ProotLaunchPlan.load(fx.paths).command();
            int at = command.indexOf("--patch");
            TestSupport.check(at > 0, "自定义渠道 patch 参数存在");
            TestSupport.eq(ProotLaunchPlan.CUSTOM_PROVIDER_GUEST_PATH, command.get(at + 1), "patch guest 路径正确");
        } finally {
            fx.close();
        }
    }

    /** 回归：没有 patch 文件时不能带 --patch（否则运行时启动失败）。 */
    private static void patchAbsentMeansNoFlag() throws Exception {
        Fixture fx = new Fixture("no-patch");
        try {
            fx.install("1.2.3", sdkManifest(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "--profile", "dsh-full")));
            List<String> command = ProotLaunchPlan.load(fx.paths).command();
            TestSupport.check(!command.contains("--patch"), "无 patch 文件不带 --patch");
        } finally {
            fx.close();
        }
    }

    /** 回归：设置工作区子目录后 -w 要指向 /root/workspace/<子目录>，且目录被创建。 */
    private static void workspaceSubdirApplies() throws Exception {
        Fixture fx = new Fixture("subdir");
        try {
            fx.install("1.2.3", sdkManifest(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "--profile", "dsh-full")));
            ProotLaunchPlan plan = ProotLaunchPlan.load(fx.paths);
            plan.applyPreferences("proj-a", "partial");
            List<String> command = plan.command();
            int at = command.indexOf("-w");
            TestSupport.check(at > 0, "-w 参数存在");
            TestSupport.eq("/root/workspace/proj-a", command.get(at + 1), "工作区子目录生效");
            TestSupport.check(new File(fx.workspace, "proj-a").isDirectory(), "子目录已创建");
        } finally {
            fx.close();
        }
    }

    /** 回归：web 子命令必须替换掉 --profile，不能出现 invalid profile name。 */
    private static void webCommandShape() throws Exception {
        Fixture fx = new Fixture("web-cmd");
        try {
            fx.install("1.2.3", sdkManifest(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "--profile", "dsh-full")));
            ProotLaunchPlan plan = ProotLaunchPlan.load(fx.paths);
            List<String> web = plan.commandWithGuest(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "web", "--no-open",
                    "--port", "0", "--host", "127.0.0.1"));
            TestSupport.check(web.contains("web"), "包含 web 子命令");
            TestSupport.check(!web.contains("--profile"), "不残留 --profile");
            TestSupport.check(!web.contains("dsh-full"), "不残留 profile 名");
            int nodeAt = web.indexOf("/opt/node/bin/node");
            TestSupport.check(nodeAt > 0 && web.get(nodeAt + 2).equals("web"), "node bin.js web 连续出现");
        } finally {
            fx.close();
        }
    }

    /** 回归：dsh web 不接受 --patch；noPatch 变体必须干净。 */
    private static void noPatchVariant() throws Exception {
        Fixture fx = new Fixture("no-patch-web");
        try {
            fx.install("1.2.3", sdkManifest(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "--profile", "dsh-full")));
            ProotLaunchPlan plan = ProotLaunchPlan.load(fx.paths);
            java.io.File dshHome = fx.paths.dshHome;
            if (!dshHome.isDirectory()) {
                TestSupport.check(dshHome.mkdirs() || dshHome.isDirectory(), "创建 dsh-home");
            }
            java.io.File patch = new java.io.File(dshHome, "custom-provider.patch.yml");
            java.io.FileOutputStream out = new java.io.FileOutputStream(patch);
            try {
                out.write("- id: x\n".getBytes("UTF-8"));
            } finally {
                out.close();
            }
            List<String> withPatch = plan.commandWithGuest(Arrays.asList("n", "b", "web"));
            List<String> without = plan.commandWithGuestNoPatch(Arrays.asList("n", "b", "web"));
            TestSupport.check(withPatch.contains("--patch"), "普通变体带 --patch");
            TestSupport.check(!without.contains("--patch"), "noPatch 变体不带 --patch");
        } finally {
            fx.close();
        }
    }

    public static void run() throws Exception {
        noPatchVariant();
        webCommandShape();
        workspaceSubdirApplies();
        patchAbsentMeansNoFlag();
        textPointerIsAccepted();
        customProviderPatchIsPassed();
        resolvesCurrentManifestAndBuildsCommand();
        rejectsBadCurrentAndManifest();
    }

    private static void resolvesCurrentManifestAndBuildsCommand() throws Exception {
        Fixture fx = new Fixture("good");
        try {
            fx.install("1.2.3", sdkManifest(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "--profile", "dsh-full")));
            ProotLaunchPlan plan = ProotLaunchPlan.load(fx.paths);
            TestSupport.eq(fx.version("1.2.3").getCanonicalPath(), plan.runtimeDir(), "runtime dir current version");
            TestSupport.eq(Arrays.asList(
                    "/opt/node/bin/node", "/opt/dsh/lib/bin.js", "--profile", "dsh-full"), plan.guestCommand(), "guest command manifest exact");

            List<String> command = plan.command();
            TestSupport.eq(fx.proot.getAbsolutePath(), command.get(0), "proot executable first");
            TestSupport.check(command.contains("--kill-on-exit"), "kill on exit");
            TestSupport.check(command.contains("--link2symlink"), "link2symlink");
            TestSupport.check(hasPair(command, "-b", "/dev"), "bind dev");
            TestSupport.check(hasPair(command, "-b", "/proc"), "bind proc");
            TestSupport.check(hasPair(command, "-b", "/sys"), "bind sys");
            TestSupport.check(hasPair(command, "-b", fx.tmp.getAbsolutePath() + ":/tmp"), "bind tmp");
            TestSupport.check(hasPair(command, "-b", fx.home.getAbsolutePath() + ":/root/.dsh"), "bind home");
            TestSupport.check(hasPair(command, "-b", fx.workspace.getAbsolutePath() + ":/root/workspace"), "bind workspace");
            // Android 版 proot 5.1.107.95 不支持 `--`；guest 命令必须直接跟在选项后面。
            TestSupport.check(!command.contains("--"), "no unsupported separator");
            TestSupport.eq(plan.guestCommand(),
                    command.subList(command.size() - plan.guestCommand().size(), command.size()),
                    "guest tail exact");

            Map<String, String> env = plan.environment();
            TestSupport.eq(fx.loader.getAbsolutePath(), env.get("PROOT_LOADER"), "loader env");
            TestSupport.eq(fx.tmp.getAbsolutePath(), env.get("PROOT_TMP_DIR"), "tmp env");
            TestSupport.eq("1", env.get("PROOT_NO_SECCOMP"), "seccomp env");
            TestSupport.eq("/root", env.get("HOME"), "home guest");
            TestSupport.eq("/root/.dsh", env.get("DSH_HOME"), "dsh home guest");
            TestSupport.eq("zh_CN.UTF-8", env.get("LANG"), "locale");
            TestSupport.check(env.get("PATH").startsWith("/opt/node/bin:"), "node guest path");
            TestSupport.eq("/root/.dsh/host-handshake.json", env.get("DSH_FULL_HOST_HANDSHAKE"),
                    "host/1 握手文件 guest 路径");
        } finally {
            fx.close();
        }
    }

    private static void rejectsBadCurrentAndManifest() throws Exception {
        Fixture missing = new Fixture("missing");
        try {
            expectIOException("missing current", new Throwing() { public void run() throws Exception { ProotLaunchPlan.load(missing.paths); }});
        } finally { missing.close(); }

        Fixture outside = new Fixture("outside");
        try {
            File other = new File(outside.root, "outside");
            other.mkdirs();
            Files.createSymbolicLink(new File(outside.runtime, "current").toPath(), other.toPath());
            expectIOException("current outside versions", new Throwing() { public void run() throws Exception { ProotLaunchPlan.load(outside.paths); }});
        } finally { outside.close(); }

        Fixture bad = new Fixture("bad-manifest");
        try {
            bad.install("x", sdkManifest(Arrays.asList("node", "--profile", "dsh-full")));
            expectIOException("guest command absolute", new Throwing() { public void run() throws Exception { ProotLaunchPlan.load(bad.paths); }});
        } finally { bad.close(); }

        Fixture profile = new Fixture("bad-profile");
        try {
            profile.install("x", sdkManifest(Arrays.asList("/opt/node/bin/node", "--profile", "sdk")));
            expectIOException("requires dsh-full profile", new Throwing() { public void run() throws Exception { ProotLaunchPlan.load(profile.paths); }});
        } finally { profile.close(); }
    }

    private static String sdkManifest(List<String> command) {
        StringBuilder out = new StringBuilder("{\"runtime\":{\"entrypoints\":{\"sdk\":{\"command\":[");
        for (int i = 0; i < command.size(); i++) {
            if (i > 0) out.append(',');
            out.append('"').append(command.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return out.append("]}}}}").toString();
    }

    private static boolean hasPair(List<String> list, String first, String second) {
        for (int i = 0; i + 1 < list.size(); i++) if (first.equals(list.get(i)) && second.equals(list.get(i + 1))) return true;
        return false;
    }

    private interface Throwing { void run() throws Exception; }

    private static void expectIOException(String label, Throwing task) throws Exception {
        try {
            task.run();
            TestSupport.check(false, label + " should fail");
        } catch (IOException expected) {
            TestSupport.check(true, label);
        }
    }

    private static final class Fixture {
        final File root;
        final File runtime;
        final File proot;
        final File loader;
        final File tmp;
        final File home;
        final File workspace;
        final ProotLaunchPlan.Paths paths;

        Fixture(String name) throws IOException {
            root = Files.createTempDirectory("dsh-proot-" + name).toFile();
            runtime = new File(root, "runtime");
            proot = new File(root, "native/libdsh_proot.so");
            loader = new File(root, "native/libdsh_loader.so");
            tmp = new File(root, "cache/proot-tmp");
            home = new File(root, "files/dsh-home");
            workspace = new File(root, "files/workspace");
            runtime.mkdirs(); proot.getParentFile().mkdirs();
            write(proot, "proot"); write(loader, "loader"); proot.setExecutable(true);
            paths = new ProotLaunchPlan.Paths(runtime, proot, loader, tmp, home, workspace);
        }

        File version(String version) { return new File(runtime, "versions/" + version); }

        void install(String version, String manifest) throws IOException {
            File dir = version(version); new File(dir, "rootfs").mkdirs();
            write(new File(dir, "payload.json"), manifest);
            File current = new File(runtime, "current");
            current.getParentFile().mkdirs();
            Files.createSymbolicLink(current.toPath(), new File("versions/" + version).toPath());
        }

        void close() throws IOException {
            Path rootPath = root.toPath();
            if (Files.exists(rootPath)) Files.walk(rootPath).sorted(java.util.Comparator.reverseOrder()).forEach((p) -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
        }
    }

    private static void write(File file, String text) throws IOException {
        file.getParentFile().mkdirs();
        FileOutputStream out = new FileOutputStream(file);
        try { out.write(text.getBytes(StandardCharsets.UTF_8)); } finally { out.close(); }
    }
}
