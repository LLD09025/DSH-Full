package com.aifenduan.dshfull.runtime;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 运行时安装器（第一阶段：本地 manifest + 已校验 staging 树，不做联网下载）。
 *
 * <p>安装流水线（与 runtime-host.md §6 对应）：</p>
 * <pre>
 * 读 manifest → 设备校验(abi/minSdk) → 扫描 staging(拒绝链接/穿越/异常条目)
 *   → 逐文件 size+sha256 → 整树 treeDigest → 复制到 .staging-&lt;version&gt;-&lt;rand&gt;（逐文件 fsync）
 *   → 写 payload.json → 原子 rename 到 versions/&lt;version&gt;
 *   → 原子写 current（旧值→previous）→ 完成；任何一步失败都不改 current
 * </pre>
 *
 * <p>网络 manifest 必须 Ed25519 验签；本机没有内置公钥（没有签名产物）时
 * 一律拒绝，不跳过校验。</p>
 */
public final class RuntimeInstaller {

    /** 网络 manifest 验签接口。第一阶段没有签名产物，所以默认实现拒绝一切 online。 */
    public interface ManifestSignatureVerifier {
        void verify(RuntimeManifest manifest) throws RuntimeManifestException;
    }

    /**
     * 目录原子移动接缝：默认 {@link File#renameTo}，测试可注入失败以验证
     * "激活失败不改 current" 这条硬规则。
     */
    public interface FileMover {
        boolean move(File from, File to);
    }

    /** 安装结果。 */
    public static final class InstallResult {
        public final String version;
        public final File versionDir;
        public final boolean alreadyInstalled;
        public final String previousVersion;

        InstallResult(String version, File versionDir, boolean alreadyInstalled, String previousVersion) {
            this.version = version;
            this.versionDir = versionDir;
            this.alreadyInstalled = alreadyInstalled;
            this.previousVersion = previousVersion;
        }
    }

    /** 回滚结果。 */
    public static final class RollbackResult {
        public final String from;
        public final String to;

        RollbackResult(String from, String to) {
            this.from = from;
            this.to = to;
        }
    }

    /** 崩溃残留清理报告。 */
    public static final class CleanupReport {
        public int removedStaging;
        public int removedTmpPointers;
        public int removedIncompleteVersions;
        public String recoveredCurrent;
    }

    private final RuntimeLayout layout;
    private final String deviceAbi;
    private final int sdkInt;
    private final ManifestSignatureVerifier onlineVerifier;
    private final FileMover fileMover;

    public RuntimeInstaller(File runtimeRoot, String deviceAbi, int sdkInt) {
        this(runtimeRoot, deviceAbi, sdkInt, Ed25519Verifier.noneInstalled(),
                new FileMover() {
                    @Override
                    public boolean move(File from, File to) {
                        return from.renameTo(to);
                    }
                });
    }

    public RuntimeInstaller(File runtimeRoot, String deviceAbi, int sdkInt,
                            ManifestSignatureVerifier onlineVerifier) {
        this(runtimeRoot, deviceAbi, sdkInt, onlineVerifier, new FileMover() {
            @Override
            public boolean move(File from, File to) {
                return from.renameTo(to);
            }
        });
    }

    /** 测试用：注入自定义移动实现（生产不要用）。 */
    public RuntimeInstaller(File runtimeRoot, String deviceAbi, int sdkInt,
                            ManifestSignatureVerifier onlineVerifier, FileMover fileMover) {
        this.layout = new RuntimeLayout(runtimeRoot);
        this.deviceAbi = deviceAbi;
        this.sdkInt = sdkInt;
        this.onlineVerifier = onlineVerifier == null
                ? Ed25519Verifier.noneInstalled() : onlineVerifier;
        this.fileMover = fileMover == null ? new FileMover() {
            @Override
            public boolean move(File from, File to) {
                return from.renameTo(to);
            }
        } : fileMover;
    }

    public RuntimeLayout layout() {
        return layout;
    }

    // ---------------- 安装 ----------------

    public InstallResult install(File manifestFile, File stagingRoot)
            throws RuntimeManifestException, IOException {
        RuntimeManifest manifest = RuntimeManifest.parse(manifestFile);
        if (manifest.isOnline()) {
            // 先验签；没有内置公钥/签名时这里就失败，绝不会"跳过验签继续装"
            onlineVerifier.verify(manifest);
            throw new RuntimeManifestException(
                    RuntimeManifestException.Code.ONLINE_NOT_SUPPORTED,
                    "第一阶段只支持离线导入：网络 manifest 验签通过，但联网下载尚未实现");
        }
        return installLocal(manifest, stagingRoot);
    }

    private InstallResult installLocal(RuntimeManifest manifest, File stagingRoot)
            throws RuntimeManifestException, IOException {
        manifest.validateForDevice(deviceAbi, sdkInt);
        if (stagingRoot == null || !stagingRoot.isDirectory()) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                    "staging 目录不存在：" + stagingRoot);
        }
        Map<String, ActualFile> actual = scanTree(stagingRoot);
        verifyAgainstManifest(manifest, actual);

        File target = layout.versionDir(manifest.version());
        if (target == null) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_VERSION,
                    "版本号不能安全作为目录名：" + manifest.version());
        }
        if (target.exists()) {
            if (verifyInstalledDir(target, manifest)) {
                // 幂等：同版本同内容，直接复用；不改 current 以外的东西
                String current = layout.currentVersion();
                if (!manifest.version().equals(current)) {
                    activate(manifest.version(), current);
                }
                return new InstallResult(manifest.version(), target, true, layout.previousVersion());
            }
            throw new RuntimeManifestException(RuntimeManifestException.Code.TARGET_CONFLICT,
                    "目标版本目录已存在但内容不符：" + target.getAbsolutePath());
        }

        long totalBytes = totalBytes(manifest);
        long usable = layout.root().getUsableSpace();
        if (usable > 0 && manifest.requiredFreeBytes() > 0 && usable < manifest.requiredFreeBytes()) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                    "存储空间不足：需要 " + manifest.requiredFreeBytes() + " B，可用 " + usable + " B");
        }
        if (usable > 0 && totalBytes > 0 && usable < totalBytes + 16L * 1024L * 1024L) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                    "存储空间不足：payload " + totalBytes + " B，可用 " + usable + " B");
        }

        File tmp = new File(layout.root(), RuntimeLayout.STAGING_PREFIX
                + manifest.version() + "-" + UUID.randomUUID().toString().substring(0, 8));
        try {
            if (!tmp.mkdirs()) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                        "无法创建 staging 目录：" + tmp);
            }
            copyTree(manifest, stagingRoot, tmp);
            writePayloadJson(manifest, tmp);
            if (!layout.versionsDir().isDirectory() && !layout.versionsDir().mkdirs()) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                        "无法创建 versions 目录：" + layout.versionsDir());
            }
            if (!fileMover.move(tmp, target)) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.ACTIVATION_FAILED,
                        "无法原子移动版本目录到 " + target.getAbsolutePath() + "（current 未改变）");
            }
        } catch (RuntimeManifestException e) {
            deleteRecursively(tmp);
            throw e;
        } catch (IOException e) {
            deleteRecursively(tmp);
            throw e;
        } catch (RuntimeException e) {
            deleteRecursively(tmp);
            throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                    "安装中断：" + e.getMessage(), e);
        }

        String oldCurrent = layout.currentVersion();
        activate(manifest.version(), oldCurrent);
        return new InstallResult(manifest.version(), target, false, layout.previousVersion());
    }

    /** 原子切 current；老版本（若目录还在）记为 previous。失败时 current 保持旧值。 */
    private void activate(String version, String oldCurrent) throws RuntimeManifestException {
        try {
            layout.writePointer(RuntimeLayout.CURRENT, version);
        } catch (IOException e) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.ACTIVATION_FAILED,
                    "写 current 指针失败（current 未改变）：" + e.getMessage(), e);
        }
        try {
            File oldDir = oldCurrent == null ? null : layout.versionDir(oldCurrent);
            if (oldDir != null && oldDir.isDirectory() && !oldCurrent.equals(version)) {
                layout.writePointer(RuntimeLayout.PREVIOUS, oldCurrent);
            } else if (oldCurrent == null || oldCurrent.equals(version)) {
                // 首次安装：清掉可能残留的 previous，避免回滚到不存在/同版本
                if (layout.previousVersion() != null) {
                    layout.clearPointer(RuntimeLayout.PREVIOUS);
                }
            }
        } catch (IOException e) {
            // previous 只是回滚便利；current 已经切好，不因此把安装判失败
            cleanupTmpPointers();
        }
    }

    // ---------------- 回滚 ----------------

    /** current → previous，previous → 旧 current（可来回切换）。失败时 current 不变。 */
    public RollbackResult rollback() throws RuntimeManifestException {
        String current = layout.currentVersion();
        String previous = layout.previousVersion();
        File previousDir = previous == null ? null : layout.versionDir(previous);
        if (previous == null || previousDir == null || !previousDir.isDirectory()) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.ROLLBACK_UNAVAILABLE,
                    "没有可回滚的上一版（current=" + current + "）");
        }
        if (previous.equals(current)) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.ROLLBACK_UNAVAILABLE,
                    "previous 与 current 相同，没有可回滚的版本");
        }
        if (!verifyInstalledDir(previousDir)) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.ROLLBACK_FAILED,
                    "上一版校验不通过，拒绝回滚：" + previous);
        }
        try {
            layout.writePointer(RuntimeLayout.CURRENT, previous);
        } catch (IOException e) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.ROLLBACK_FAILED,
                    "写 current 失败（未回滚）：" + e.getMessage(), e);
        }
        try {
            File currentDir = current == null ? null : layout.versionDir(current);
            if (currentDir != null && currentDir.isDirectory()) {
                layout.writePointer(RuntimeLayout.PREVIOUS, current);
            } else {
                layout.clearPointer(RuntimeLayout.PREVIOUS);
            }
        } catch (IOException e) {
            cleanupTmpPointers();
        }
        return new RollbackResult(current, previous);
    }

    // ---------------- 崩溃清理 ----------------

    /**
     * 冷启动清理：
     * <ol>
     *   <li>删 {@code .staging-*} 与 {@code current.tmp-*} / {@code previous.tmp-*}；</li>
     *   <li>删没有 payload.json 的残缺版本目录；</li>
     *   <li>current 指向不存在的版本时，用 previous 恢复（previous 也无效则清空 current）。</li>
     * </ol>
     */
    public CleanupReport cleanupStale() {
        CleanupReport report = new CleanupReport();
        File root = layout.root();
        if (!root.isDirectory()) {
            return report;
        }
        File[] children = root.listFiles();
        if (children != null) {
            for (File child : children) {
                String name = child.getName();
                if (name.startsWith(RuntimeLayout.STAGING_PREFIX)) {
                    if (deleteRecursively(child)) {
                        report.removedStaging++;
                    }
                } else if (name.startsWith(RuntimeLayout.CURRENT + RuntimeLayout.TMP_PREFIX)
                        || name.startsWith(RuntimeLayout.PREVIOUS + RuntimeLayout.TMP_PREFIX)) {
                    //noinspection ResultOfMethodCallIgnored
                    child.delete();
                }
            }
        }
        File versions = layout.versionsDir();
        File[] versionDirs = versions.listFiles();
        if (versionDirs != null) {
            for (File dir : versionDirs) {
                if (!dir.isDirectory()) {
                    continue;
                }
                File payload = new File(dir, "payload.json");
                if (!payload.isFile()) {
                    if (deleteRecursively(dir)) {
                        report.removedIncompleteVersions++;
                    }
                }
            }
        }
        String current = layout.currentVersion();
        File currentDir = current == null ? null : layout.versionDir(current);
        if (current != null && (currentDir == null || !currentDir.isDirectory())) {
            String previous = layout.previousVersion();
            File previousDir = previous == null ? null : layout.versionDir(previous);
            try {
                if (previousDir != null && previousDir.isDirectory()) {
                    layout.writePointer(RuntimeLayout.CURRENT, previous);
                    layout.clearPointer(RuntimeLayout.PREVIOUS);
                    report.recoveredCurrent = previous;
                } else {
                    layout.clearPointer(RuntimeLayout.CURRENT);
                }
            } catch (IOException ignored) {
                // 清理失败不阻塞启动；下次再试
            }
        }
        return report;
    }

    // ---------------- 已安装版本校验 ----------------

    /** 校验一个已安装版本目录：payload.json 清单 + 文件/摘要；任何异常都返回 false。 */
    public boolean verifyInstalledDir(File versionDir) {
        if (versionDir == null || !versionDir.isDirectory()) {
            return false;
        }
        File payload = new File(versionDir, "payload.json");
        if (!payload.isFile()) {
            return false;
        }
        try {
            RuntimeManifest manifest = RuntimeManifest.parse(payload);
            return verifyInstalledDir(versionDir, manifest);
        } catch (RuntimeManifestException e) {
            return false;
        }
    }

    private boolean verifyInstalledDir(File versionDir, RuntimeManifest manifest) {
        try {
            Map<String, ActualFile> actual = scanTree(versionDir);
            actual.remove("payload.json");
            actual.remove("STAMP.json");
            verifyAgainstManifest(manifest, actual);
            return true;
        } catch (RuntimeManifestException e) {
            return false;
        }
    }

    // ---------------- 目录扫描 / 校验 ----------------

    private Map<String, ActualFile> scanTree(File root) throws RuntimeManifestException {
        File canonicalRoot;
        try {
            canonicalRoot = root.getCanonicalFile();
        } catch (IOException e) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                    "无法解析目录：" + root, e);
        }
        Map<String, ActualFile> files = new LinkedHashMap<String, ActualFile>();
        List<File> stack = new ArrayList<File>();
        List<String> stackRel = new ArrayList<String>();
        stack.add(canonicalRoot);
        stackRel.add("");
        int count = 0;
        while (!stack.isEmpty()) {
            File dir = stack.remove(stack.size() - 1);
            String relDir = stackRel.remove(stackRel.size() - 1);
            File[] children = dir.listFiles();
            if (children == null) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                        "无法读取目录：" + dir);
            }
            for (File child : children) {
                String name = child.getName();
                String rel = relDir.isEmpty() ? name : relDir + "/" + name;
                if (isAuxFile(rel)) {
                    continue; // 安装器生成的元数据文件，不属于清单树
                }
                String unsafe = RuntimeManifest.unsafePathReason(rel);
                if (unsafe != null) {
                    throw new RuntimeManifestException(RuntimeManifestException.Code.PATH_UNSAFE,
                            "staging 里有不安全路径（" + unsafe + "）：" + rel);
                }
                File canonicalChild;
                try {
                    canonicalChild = child.getCanonicalFile();
                } catch (IOException e) {
                    throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                            "无法解析条目：" + rel, e);
                }
                File canonicalParent = canonicalChild.getParentFile();
                if (canonicalParent == null || !canonicalParent.equals(dir)
                        || !canonicalChild.equals(child.getAbsoluteFile())) {
                    throw new RuntimeManifestException(RuntimeManifestException.Code.SYMLINK,
                            "拒绝符号链接/重定向条目：" + rel);
                }
                if (canonicalChild.isDirectory()) {
                    stack.add(canonicalChild);
                    stackRel.add(rel);
                    continue;
                }
                if (!canonicalChild.isFile()) {
                    throw new RuntimeManifestException(RuntimeManifestException.Code.NOT_REGULAR,
                            "拒绝非普通文件（设备/FIFO/socket）：" + rel);
                }
                count++;
                if (count > RuntimeManifest.MAX_FILES) {
                    throw new RuntimeManifestException(RuntimeManifestException.Code.TOO_MANY_FILES,
                            "条目数超上限：" + count);
                }
                long size = canonicalChild.length();
                if (size > RuntimeManifest.MAX_FILE_BYTES) {
                    throw new RuntimeManifestException(RuntimeManifestException.Code.FILE_TOO_LARGE,
                            "单文件超上限：" + rel);
                }
                String sha;
                try {
                    sha = RuntimeManifest.sha256Hex(canonicalChild);
                } catch (IOException e) {
                    throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                            "读文件失败：" + rel, e);
                }
                files.put(rel, new ActualFile(canonicalChild, size, sha));
            }
        }
        return files;
    }

    private void verifyAgainstManifest(RuntimeManifest manifest, Map<String, ActualFile> actual)
            throws RuntimeManifestException {
        for (RuntimeManifest.FileEntry expected : manifest.files()) {
            ActualFile found = actual.get(expected.path);
            if (found == null) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.MISSING_FILE,
                        "staging 缺少清单要求的文件：" + expected.path);
            }
            if (found.size != expected.size) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.SIZE_MISMATCH,
                        "大小不符：" + expected.path + "（清单 " + expected.size + "，实际 " + found.size + "）");
            }
            if (!found.sha256.equals(expected.sha256)) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.HASH_MISMATCH,
                        "sha256 不符：" + expected.path);
            }
        }
        for (String path : actual.keySet()) {
            if (manifest.file(path) == null && !isAuxFile(path)) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.UNEXPECTED_FILE,
                        "staging 有清单外文件：" + path);
            }
        }
        List<String> paths = new ArrayList<String>(actual.keySet());
        Collections.sort(paths);
        List<RuntimeManifest.FileEntry> entries = new ArrayList<RuntimeManifest.FileEntry>();
        for (String path : paths) {
            if (isAuxFile(path)) {
                continue;
            }
            ActualFile file = actual.get(path);
            entries.add(new RuntimeManifest.FileEntry(path, file.size, file.sha256));
        }
        String digest = RuntimeManifest.computeTreeDigest(entries);
        if (!digest.equals(manifest.treeDigest())) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.TREE_DIGEST_MISMATCH,
                    "整树摘要不符（清单 " + manifest.treeDigest() + "，实际 " + digest + "）");
        }
    }

    private static boolean isAuxFile(String path) {
        return "payload.json".equals(path) || "STAMP.json".equals(path);
    }

    // ---------------- 复制 ----------------

    private void copyTree(RuntimeManifest manifest, File stagingRoot, File destRoot)
            throws IOException, RuntimeManifestException {
        for (RuntimeManifest.FileEntry entry : manifest.files()) {
            File source = new File(stagingRoot, entry.path);
            File dest = new File(destRoot, entry.path);
            File parent = dest.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("无法创建目录：" + parent);
            }
            InputStream in = null;
            OutputStream out = null;
            try {
                in = new FileInputStream(source);
                out = new FileOutputStream(dest);
                byte[] buffer = new byte[64 * 1024];
                long written = 0;
                int count;
                while ((count = in.read(buffer)) > 0) {
                    written += count;
                    if (written > entry.size) {
                        throw new RuntimeManifestException(RuntimeManifestException.Code.SIZE_MISMATCH,
                                "复制过程中文件变长：" + entry.path);
                    }
                    out.write(buffer, 0, count);
                }
                out.flush();
                ((FileOutputStream) out).getFD().sync();
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            if (entry.path.equals(manifest.entry()) || entry.path.startsWith("bin/")) {
                //noinspection ResultOfMethodCallIgnored
                dest.setExecutable(true, false);
            }
        }
    }

    private void writePayloadJson(RuntimeManifest manifest, File destRoot) throws IOException {
        File payload = new File(destRoot, "payload.json");
        FileOutputStream out = new FileOutputStream(payload);
        try {
            out.write(manifest.rawJson().getBytes("UTF-8"));
            out.flush();
            out.getFD().sync();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---------------- 清理工具 ----------------

    private void cleanupTmpPointers() {
        File[] children = layout.root().listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            String name = child.getName();
            if (name.startsWith(RuntimeLayout.CURRENT + RuntimeLayout.TMP_PREFIX)
                    || name.startsWith(RuntimeLayout.PREVIOUS + RuntimeLayout.TMP_PREFIX)) {
                //noinspection ResultOfMethodCallIgnored
                child.delete();
            }
        }
    }

    static boolean deleteRecursively(File file) {
        if (file == null) {
            return false;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        return file.delete();
    }

    private static long totalBytes(RuntimeManifest manifest) {
        long total = 0;
        for (RuntimeManifest.FileEntry entry : manifest.files()) {
            total += entry.size;
        }
        return total;
    }

    // ---------------- Ed25519 验签 ----------------

    /**
     * Ed25519 验签（网络 manifest 用）。
     *
     * <p>本机没有内置公钥（没有签名产物），所以 {@link #noneInstalled()} 对任何 online
     * manifest 都会抛 {@code ONLINE_SIGNATURE_REQUIRED}——这不是"跳过"，是明确拒绝。</p>
     */
    public static final class Ed25519Verifier implements ManifestSignatureVerifier {

        private static final byte[] ED25519_SPKI_PREFIX = new byte[]{
                0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
        };

        private final Map<String, byte[]> pinnedKeys;

        private Ed25519Verifier(Map<String, byte[]> pinnedKeys) {
            this.pinnedKeys = pinnedKeys;
        }

        public static Ed25519Verifier noneInstalled() {
            return new Ed25519Verifier(Collections.<String, byte[]>emptyMap());
        }

        /** keyId → 32 字节 raw Ed25519 公钥。内置公钥只能来自 APK 常量，不接受运行时替换。 */
        public static Ed25519Verifier withPinnedKeys(Map<String, byte[]> keys) {
            Map<String, byte[]> copy = new HashMap<String, byte[]>();
            if (keys != null) {
                for (Map.Entry<String, byte[]> entry : keys.entrySet()) {
                    copy.put(entry.getKey(), entry.getValue().clone());
                }
            }
            return new Ed25519Verifier(copy);
        }

        @Override
        public void verify(RuntimeManifest manifest) throws RuntimeManifestException {
            RuntimeManifest.Signature signature = manifest.signature();
            if (signature == null) {
                throw new RuntimeManifestException(
                        RuntimeManifestException.Code.ONLINE_SIGNATURE_REQUIRED,
                        "网络 manifest 没有签名；拒绝安装（不能跳过验签）");
            }
            if (!signature.isEd25519()) {
                throw new RuntimeManifestException(
                        RuntimeManifestException.Code.ONLINE_SIGNATURE_INVALID,
                        "不支持的签名算法：" + signature.algo);
            }
            byte[] rawKey = signature.keyId == null ? null : pinnedKeys.get(signature.keyId);
            if (rawKey == null || rawKey.length != 32) {
                throw new RuntimeManifestException(
                        RuntimeManifestException.Code.ONLINE_SIGNATURE_REQUIRED,
                        "本机没有内置公钥（keyId=" + signature.keyId + "）：没有签名产物，拒绝 online");
            }
            if (signature.sig == null || signature.sig.length() < 64) {
                throw new RuntimeManifestException(
                        RuntimeManifestException.Code.ONLINE_SIGNATURE_INVALID, "签名内容为空或过短");
            }
            try {
                PublicKey publicKey = KeyFactory.getInstance("Ed25519")
                        .generatePublic(new X509EncodedKeySpec(withSpkiPrefix(rawKey)));
                Signature verifier = Signature.getInstance("Ed25519");
                verifier.initVerify(publicKey);
                verifier.update(manifest.canonicalBytesForSignature());
                if (!verifier.verify(hexToBytes(signature.sig))) {
                    throw new RuntimeManifestException(
                            RuntimeManifestException.Code.ONLINE_SIGNATURE_INVALID, "Ed25519 签名验证失败");
                }
            } catch (RuntimeManifestException e) {
                throw e;
            } catch (Exception e) {
                // 平台没有 Ed25519 实现时不能认定"通过"，只能拒绝
                throw new RuntimeManifestException(
                        RuntimeManifestException.Code.ONLINE_SIGNATURE_REQUIRED,
                        "当前平台无法验证 Ed25519，拒绝 online：" + e.getClass().getSimpleName());
            }
        }

        private static byte[] withSpkiPrefix(byte[] rawKey) {
            byte[] result = new byte[ED25519_SPKI_PREFIX.length + rawKey.length];
            System.arraycopy(ED25519_SPKI_PREFIX, 0, result, 0, ED25519_SPKI_PREFIX.length);
            System.arraycopy(rawKey, 0, result, ED25519_SPKI_PREFIX.length, rawKey.length);
            return result;
        }

        private static byte[] hexToBytes(String hex) {
            int length = hex.length();
            if (length % 2 != 0) {
                throw new IllegalArgumentException("签名不是偶数长度");
            }
            byte[] out = new byte[length / 2];
            for (int i = 0; i < length; i += 2) {
                out[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
            }
            return out;
        }
    }

    /** 扫描得到的真实文件。 */
    private static final class ActualFile {
        final File file;
        final long size;
        final String sha256;

        ActualFile(File file, long size, String sha256) {
            this.file = file;
            this.size = size;
            this.sha256 = sha256;
        }
    }
}
