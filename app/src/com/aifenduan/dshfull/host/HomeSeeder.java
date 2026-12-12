package com.aifenduan.dshfull.host;

import android.content.Context;

import com.aifenduan.dshfull.runtime.RuntimeLayout;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 首次启动前把 payload 里内置的 {@code rootfs/root/.dsh} 播种到宿主 {@code files/dsh-home}。
 *
 * <p>为什么要播种：启动时 proot 会把宿主的 dsh-home 绑定到 guest 的 /root/.dsh，
 * 这会盖住 payload 里自带的 profile，导致运行时找不到 {@code dsh-full} profile。
 * 播种只做一次，之后 dsh-home 归用户所有（凭据、会话都在里面，不会被覆盖）。</p>
 */
final class HomeSeeder {

    private HomeSeeder() {
    }

    /** 返回是否发生了播种。 */
    /**
     * 补一个 profile（例如 web）：老用户的 dsh-home 里只有 dsh-full，
     * 缺少 web profile 会让「完整工作台」起不来。只在缺失时复制，不覆盖用户数据。
     */
    static void ensureProfile(Context context, String profile) {
        try {
            File home = new File(context.getFilesDir(), "dsh-home");
            File target = new File(home, "profiles/" + profile);
            if (new File(target, "package.json").isFile()) return;
            RuntimeLayout layout = new RuntimeLayout(new File(context.getFilesDir(), "runtime"));
            File versionDir = layout.currentDir();
            if (versionDir == null) return;
            File source = new File(versionDir, "rootfs/root/.dsh/profiles/" + profile);
            if (!source.isDirectory()) {
                LogFile.write("seed", "payload 里没有 profile：" + profile);
                return;
            }
            copyTree(source, target);
            LogFile.write("seed", "已补齐 profile：" + profile);
        } catch (Throwable error) {
            LogFile.write("seed", "补齐 profile 失败：" + profile + " · " + error.getMessage());
        }
    }

    static boolean ensure(Context context) {
        File files = context.getFilesDir();
        File home = new File(files, "dsh-home");
        File marker = new File(home, "profiles/dsh-full/package.json");
        if (marker.isFile()) {
            return false;
        }
        File runtimeRoot = new File(files, "runtime");
        RuntimeLayout layout = new RuntimeLayout(runtimeRoot);
        File versionDir = layout.currentDir();
        if (versionDir == null) {
            return false;
        }
        File source = new File(versionDir, "rootfs/root/.dsh");
        if (!source.isDirectory()) {
            LogFile.write("seed", "payload 里没有内置 dsh-home：" + source);
            return false;
        }
        try {
            copyTree(source, home);
            HostPluginSync.sync(context);
            LogFile.write("seed", "已播种 profile 到 " + home.getAbsolutePath());
            return true;
        } catch (IOException error) {
            LogFile.write("seed", "播种 profile 失败：" + error.getMessage());
            return false;
        }
    }

    private static void copyTree(File source, File target) throws IOException {
        if (source.isDirectory()) {
            if (!target.isDirectory() && !target.mkdirs() && !target.isDirectory()) {
                throw new IOException("无法创建目录：" + target);
            }
            File[] children = source.listFiles();
            if (children == null) return;
            for (File child : children) {
                copyTree(child, new File(target, child.getName()));
            }
            return;
        }
        // 关键：已存在的文件一律不覆盖。播种只补齐缺失的 profile，
        // 绝不能冲掉用户的凭据、会话与自定义渠道配置。
        if (target.isFile()) {
            return;
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("无法创建目录：" + parent);
        }
        InputStream in = new FileInputStream(source);
        OutputStream out = new FileOutputStream(target);
        try {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            out.flush();
        } finally {
            try { out.close(); } catch (IOException ignored) { }
            try { in.close(); } catch (IOException ignored) { }
        }
    }
}
