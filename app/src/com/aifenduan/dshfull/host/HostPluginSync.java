package com.aifenduan.dshfull.host;

import android.content.Context;
import android.content.res.AssetManager;

import com.aifenduan.dshfull.runtime.RuntimeLayout;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 把 APK 里自带的新版 host 插件同步进已安装的运行时 profile。
 *
 * <p>为什么需要：运行时包里的 profile 是打包时的快照；插件升级（例如新增手机操控 phone/*
 * 方法）通过 APK 随身携带，安装/启动时覆盖进 profile，避免为了 60 KB 代码重打 97 MB 运行时包。</p>
 *
 * <p>只覆盖本产品自己的插件目录，不动 dsh-home 里的用户数据和其它插件。</p>
 */
final class HostPluginSync {

    private static final String ASSET_ROOT = "hostplugin";
    private static final String PLUGIN_NAME = "local-dsh-full-host";
    private static final String[] FILES = {
            "package.json", "cordis.patch.yml",
            "lib/index.js", "lib/host-api.js", "lib/protocol.js", "lib/server.js",
            "lib/adapters.js", "lib/fs-roots.js", "lib/phone.js",
    };

    private HostPluginSync() {
    }

    /** 返回同步到的文件数；运行时未安装时返回 0。 */
    static int sync(Context context) {
        File runtimeRoot = new File(context.getFilesDir(), "runtime");
        String version = new RuntimeLayout(runtimeRoot).currentVersion();
        if (version == null) {
            return 0;
        }
        File versionDir = new RuntimeLayout(runtimeRoot).versionDir(version);
        if (versionDir == null) {
            return 0;
        }
        int written = 0;
        // 真正被运行时使用的是宿主 dsh-home（proot 绑定 /root/.dsh），先同步这份
        File homeProfile = new File(context.getFilesDir(), "dsh-home/profiles/dsh-full");
        if (homeProfile.isDirectory()) {
            written += copyInto(context, new File(homeProfile, "plugins/" + PLUGIN_NAME));
            File homeModules = new File(homeProfile, "node_modules/" + PLUGIN_NAME);
            if (homeModules.isDirectory()) {
                written += copyInto(context, homeModules);
            }
        }
        File profile = new File(versionDir, "rootfs/root/.dsh/profiles/dsh-full");
        if (!profile.isDirectory()) {
            return written;
        }
        // 覆盖两处：插件源码目录，以及 install-profile 建出来的 node_modules 副本
        written += copyInto(context, new File(profile, "plugins/" + PLUGIN_NAME));
        File modulesCopy = new File(profile, "node_modules/" + PLUGIN_NAME);
        if (modulesCopy.isDirectory()) {
            written += copyInto(context, modulesCopy);
        }
        return written;
    }

    private static int copyInto(Context context, File targetDir) {
        if (targetDir == null) return 0;
        AssetManager assets = context.getAssets();
        int count = 0;
        for (String relative : FILES) {
            File target = new File(targetDir, relative);
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                continue;
            }
            InputStream in = null;
            OutputStream out = null;
            try {
                in = assets.open(ASSET_ROOT + "/" + relative);
                out = new FileOutputStream(target);
                byte[] buffer = new byte[32 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
                out.flush();
                ((FileOutputStream) out).getFD().sync();
                count++;
            } catch (IOException error) {
                // 单个文件失败不影响其它文件；调用方只看是否有更新
            } finally {
                close(out);
                close(in);
            }
        }
        return count;
    }

    private static void close(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }
}
