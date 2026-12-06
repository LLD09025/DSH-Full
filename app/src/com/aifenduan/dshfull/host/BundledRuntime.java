package com.aifenduan.dshfull.host;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 内置运行时包：APK 的 {@code assets/payload/dsh-runtime.tar.gz} 里带着完整引擎，
 * 首次启动时自动释放到 App 私有缓存，再交给 {@link PayloadPackageInstaller} 校验安装。
 *
 * <p>用户不需要选包、不需要联网、不需要 SD 卡权限。释放用流式复制，失败会删除半成品。</p>
 */
final class BundledRuntime {

    static final String ASSET_PATH = "payload/dsh-runtime.tar.gz";
    /** 缓存名带 APK 版本号：App 升级后必然重新释放，不会复用旧运行时包。 */
    private static String cacheName(Context context) {
        int code = 0;
        try {
            code = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionCode;
        } catch (Exception ignored) {
        }
        return "bundled-runtime-v" + code + ".tar.gz";
    }

    private BundledRuntime() {
    }

    /** APK 里是否带了内置运行时。 */
    static boolean isBundled(Context context) {
        AssetManager assets = context.getAssets();
        InputStream in = null;
        try {
            in = assets.open(ASSET_PATH);
            return true;
        } catch (IOException missing) {
            return false;
        } finally {
            close(in);
        }
    }

    /**
     * 把内置包释放到缓存目录（已存在且大小一致则复用），返回可直接导入的文件。
     */
    static File stage(Context context, Progress progress) throws IOException {
        File target = new File(context.getCacheDir(), cacheName(context));
        cleanOldCache(context, target);
        AssetManager assets = context.getAssets();
        InputStream probe = null;
        long assetSize;
        try {
            probe = assets.open(ASSET_PATH);
            assetSize = probe.available();
        } finally {
            close(probe);
        }
        if (target.isFile() && target.length() == assetSize) {
            if (progress != null) progress.report("内置运行时已就绪", 5, mg(assetSize));
            return target;
        }
        if (target.exists() && !target.delete()) {
            throw new IOException("无法清理旧的缓存包：" + target);
        }
        InputStream in = null;
        OutputStream out = null;
        try {
            in = assets.open(ASSET_PATH);
            out = new FileOutputStream(target);
            byte[] buffer = new byte[128 * 1024];
            long copied = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                copied += read;
                if (progress != null && assetSize > 0) {
                    progress.report("释放内置运行时", (int) Math.min(50, copied * 50 / assetSize), mg(copied) + " / " + mg(assetSize));
                }
            }
            out.flush();
            ((FileOutputStream) out).getFD().sync();
        } catch (IOException error) {
            if (target.exists() && !target.delete()) {
                // 保留错误原文
            }
            throw error;
        } finally {
            close(out);
            close(in);
        }
        return target;
    }

    interface Progress {
        void report(String stage, int percent, String detail);
    }

    static String mg(long bytes) {
        return (bytes / 1024 / 1024) + " MB";
    }

    private static void close(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    /** 删除其它版本的缓存包，避免白占 80 MB。 */
    private static void cleanOldCache(Context context, File keep) {
        File dir = context.getCacheDir();
        File[] entries = dir == null ? null : dir.listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            String name = entry.getName();
            if (name.startsWith("bundled-runtime") && name.endsWith(".tar.gz") && !name.equals(keep.getName())) {
                entry.delete();
            }
        }
    }
}
