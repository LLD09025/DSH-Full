package com.aifenduan.dshfull.runtime;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.UUID;

/**
 * files/runtime 的目录布局与两个文本指针（current / previous）。
 *
 * <p>指针是普通文本文件而不是目录符号链接（理由见 runtime-host.md §6.3）：
 * 原子写法 = 写 {@code <name>.tmp-<random>} → fsync → {@link File#renameTo}。</p>
 *
 * <p>只使用 java.io（minSdk 24 没有 java.nio.file）。所有从指针读出的版本号先过
 * {@link #isSafeVersionName}，防止被篡改的指针把路径带出 versions/。</p>
 */
public final class RuntimeLayout {

    public static final String CURRENT = "current";
    public static final String PREVIOUS = "previous";
    public static final String VERSIONS = "versions";
    public static final String STAGING_PREFIX = ".staging-";
    public static final String TMP_PREFIX = ".tmp-";

    private final File root;

    public RuntimeLayout(File runtimeRoot) {
        if (runtimeRoot == null) {
            throw new IllegalArgumentException("runtimeRoot 不能为空");
        }
        this.root = runtimeRoot;
    }

    public File root() {
        return root;
    }

    public File versionsDir() {
        return new File(root, VERSIONS);
    }

    public File currentPointerFile() {
        return new File(root, CURRENT);
    }

    public File previousPointerFile() {
        return new File(root, PREVIOUS);
    }

    /** 版本目录；版本号不安全时返回 null（调用方必须当"不存在"处理）。 */
    public File versionDir(String version) {
        if (!isSafeVersionName(version)) {
            return null;
        }
        return new File(versionsDir(), version);
    }

    public String currentVersion() {
        return readPointer(currentPointerFile());
    }

    public String previousVersion() {
        return readPointer(previousPointerFile());
    }

    public File currentDir() {
        String version = currentVersion();
        return version == null ? null : versionDir(version);
    }

    public File previousDir() {
        String version = previousVersion();
        return version == null ? null : versionDir(version);
    }

    /** 原子写指针；写失败不会破坏旧值（旧值只会在 rename 成功那一刻被替换）。 */
    public void writePointer(String name, String value) throws IOException {
        if (!CURRENT.equals(name) && !PREVIOUS.equals(name)) {
            throw new IllegalArgumentException("未知指针：" + name);
        }
        if (!isSafeVersionName(value)) {
            throw new IOException("拒绝写入不安全的版本号：" + value);
        }
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new IOException("无法创建目录：" + root);
        }
        File target = new File(root, name);
        File tmp = new File(root, name + TMP_PREFIX + UUID.randomUUID());
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(value.getBytes("UTF-8"));
            out.write('\n');
            out.flush();
            out.getFD().sync();
            out.close();
            out = null;
            if (!tmp.renameTo(target)) {
                throw new IOException("原子替换指针失败：" + name);
            }
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    public void clearPointer(String name) {
        //noinspection ResultOfMethodCallIgnored
        new File(root, name).delete();
    }

    static String readPointer(File file) {
        if (!file.isFile()) {
            return null;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] buffer = new byte[128];
            int count = in.read(buffer);
            if (count <= 0) {
                return null;
            }
            String text = new String(buffer, 0, count, "UTF-8").trim();
            if (text.isEmpty() || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
                return null;
            }
            return isSafeVersionName(text) ? text : null;
        } catch (IOException e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 版本号既要是语义化版本，也要能安全地当目录名（无分隔符/控制字符/保留名）。 */
    public static boolean isSafeVersionName(String version) {
        if (version == null) {
            return false;
        }
        if (version.isEmpty() || version.length() > 64) {
            return false;
        }
        if (".".equals(version) || "..".equals(version)) {
            return false;
        }
        if (!Character.isLetterOrDigit(version.charAt(0))) {
            return false;
        }
        for (int i = 0; i < version.length(); i++) {
            char c = version.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** 供安装器 fsync 单个文件用；Android 上 getFD().sync() 可用。 */
    static void syncFile(File file) throws IOException {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            raf.getFD().sync();
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
