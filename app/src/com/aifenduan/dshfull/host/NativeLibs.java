package com.aifenduan.dshfull.host;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 把 APK assets/libs 里的第三方运行库（proot 依赖的 libtalloc / libandroid-shmem）
 * 释放到 App 私有目录 {@code files/runtime/lib}。数据目录不可执行，但可以只读加载共享库，
 * 因此这里只放 .so 供 linker 通过 LD_LIBRARY_PATH 查找；可执行文件仍然只从 nativeLibraryDir 走。
 */
final class NativeLibs {

    static final String[] FILES = {"libtalloc.so.2", "libandroid-shmem.so"};

    private NativeLibs() {
    }

    /** 幂等：按大小判断是否已释放；任何失败返回 false，由上层如实显示“启动器未就绪”。 */
    static File ensure(Context context) {
        File dir = new File(context.getFilesDir(), "runtime/lib");
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        for (String name : FILES) {
            File target = new File(dir, name);
            try {
                long assetSize = assetSize(context, name);
                if (target.isFile() && target.length() == assetSize) continue;
                copy(context, name, target);
            } catch (IOException error) {
                return null;
            }
        }
        return dir;
    }

    private static long assetSize(Context context, String name) throws IOException {
        InputStream in = null;
        try {
            in = context.getAssets().open("libs/" + name);
            return in.available();
        } finally {
            close(in);
        }
    }

    private static void copy(Context context, String name, File target) throws IOException {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = context.getAssets().open("libs/" + name);
            out = new FileOutputStream(target);
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            out.flush();
        } finally {
            close(out);
            close(in);
        }
        if (!target.setReadable(true, true)) {
            // 只读权限失败不致命：linker 仍可按自身身份读取
        }
    }

    private static void close(java.io.Closeable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (IOException ignored) {
        }
    }
}
