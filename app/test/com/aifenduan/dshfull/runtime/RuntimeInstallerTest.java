package com.aifenduan.dshfull.runtime;

import com.aifenduan.dshfull.TestSupport;
import com.aifenduan.dshfull.json.Json;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;

/**
 * RuntimeManifest / RuntimeInstaller 的 JVM 测试：本地 manifest + staging 树。
 *
 * 覆盖任务要求：成功安装、hash 错误、路径穿越、激活失败、回滚；
 * 另外覆盖 schema/abi/version、缺文件、多余文件、符号链接、清单摘要被改、
 * Ed25519 网络 manifest 必须拒绝、崩溃残留清理。
 */
public final class RuntimeInstallerTest {

    private static final String ABI = "arm64-v8a";
    private static final int SDK = 34;

    private static File tempBase;

    private RuntimeInstallerTest() {
    }

    public static void run() throws Exception {
        System.out.println();
        System.out.println("== RuntimeInstaller（本地 manifest + staging 树） ==");
        tempBase = new File(System.getProperty("java.io.tmpdir"),
                "dsh-runtime-installer-test-" + UUID.randomUUID().toString().substring(0, 8));
        if (!tempBase.mkdirs()) {
            throw new IOException("无法创建测试临时目录：" + tempBase);
        }
        try {
            testSuccess();
            testIdempotentInstall();
            testHashMismatch();
            testTraversalRejected();
            testMissingFile();
            testUnexpectedFileAndSymlink();
            testBadDigest();
            testSchemaAbiVersion();
            testSpaceGuard();
            testActivationFailure();
            testRollback();
            testCleanupStale();
            testOnlineRejected();
            testManifestEntryRules();
        } finally {
            deleteRecursively(tempBase);
        }
    }

    // ---------------- 成功 + 幂等 ----------------

    private static void testSuccess() throws Exception {
        File root = newRoot("success");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        File staging = stage("good", "success-staging");
        RuntimeInstaller.InstallResult result = installer.install(manifest("good"), staging);

        TestSupport.eq("0.2.2-rc.1", result.version, "安装：版本号取自 manifest.runtime.version");
        TestSupport.check(!result.alreadyInstalled, "安装：首次安装不是 alreadyInstalled");
        RuntimeLayout layout = installer.layout();
        TestSupport.eq("0.2.2-rc.1", layout.currentVersion(), "安装：current 指针指向新版本");
        TestSupport.check(layout.previousVersion() == null, "安装：首次安装没有 previous");
        File versionDir = layout.currentDir();
        TestSupport.check(versionDir != null && versionDir.isDirectory(), "安装：versions/<version> 目录存在");
        File entry = new File(versionDir, "bin/dsh");
        TestSupport.check(entry.isFile(), "安装：entry 文件落在版本目录里");
        TestSupport.check(entry.canExecute(), "安装：bin/ 下文件尽力设置可执行位");
        File payload = new File(versionDir, "payload.json");
        TestSupport.check(payload.isFile(), "安装：版本目录里有 payload.json 副本");
        RuntimeManifest copy = RuntimeManifest.parse(payload);
        TestSupport.eq("dsh-runtime-0.2.2-rc.1-arm64-fixture", copy.manifestId(),
                "安装：payload.json 可再解析且 manifestId 一致");
        TestSupport.check(!hasStagingLeftover(root), "安装：没有 .staging-* 残留");
        TestSupport.check(installer.verifyInstalledDir(versionDir), "安装：已安装目录可通过复核");
    }

    private static void testIdempotentInstall() throws Exception {
        File root = newRoot("idempotent");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        installer.install(manifest("good"), stage("good", "idem-1"));
        RuntimeInstaller.InstallResult again =
                installer.install(manifest("good"), stage("good", "idem-2"));
        TestSupport.check(again.alreadyInstalled, "幂等：同版本同内容重复安装是幂等");
        TestSupport.eq("0.2.2-rc.1", installer.layout().currentVersion(), "幂等：current 不变");
        TestSupport.check(installer.layout().previousVersion() == null, "幂等：幂等安装不产生 previous");
    }

    // ---------------- 安全校验 ----------------

    private static void testHashMismatch() throws Exception {
        File root = newRoot("hash");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        File staging = stage("good", "hash-staging");
        // 等长篡改：文件大小不变，只有 sha256 变 → 必须命中 HASH_MISMATCH（不是 SIZE_MISMATCH）
        tamperSameSize(new File(staging, "bin/dsh"));
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("good"), staging);
            }
        }, RuntimeManifestException.Code.HASH_MISMATCH, "安全：文件被篡改 → HASH_MISMATCH");
        TestSupport.check(installer.layout().currentVersion() == null,
                "安全：hash 失败时 current 仍为空（没有半装状态）");
        TestSupport.check(!hasStagingLeftover(root), "安全：hash 失败后没有 staging 残留");
    }

    private static void testTraversalRejected() throws Exception {
        File root = newRoot("traversal");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(TestSupport.fixturesDir().toPath()
                        .resolve("runtime/traversal/manifest.json").toFile(), stage("good", "trav"));
            }
        }, RuntimeManifestException.Code.PATH_UNSAFE, "安全：manifest 里 ../ 与绝对路径 → PATH_UNSAFE");
        TestSupport.check(installer.layout().currentVersion() == null, "安全：穿越 manifest 不会安装");
    }

    private static void testMissingFile() throws Exception {
        File root = newRoot("missing");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("missing"), stage("good", "missing-stage"));
            }
        }, RuntimeManifestException.Code.MISSING_FILE, "安全：staging 缺清单文件 → MISSING_FILE");
    }

    private static void testUnexpectedFileAndSymlink() throws Exception {
        File root = newRoot("unexpected");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        final File staging = stage("good", "unexpected-stage");
        writeFile(new File(staging, "extra.txt"), "not in manifest\n");
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("good"), staging);
            }
        }, RuntimeManifestException.Code.UNEXPECTED_FILE, "安全：staging 有多余文件 → UNEXPECTED_FILE");

        File root2 = newRoot("symlink");
        RuntimeInstaller installer2 = new RuntimeInstaller(root2, ABI, SDK);
        final File staging2 = stage("good", "symlink-stage");
        File outside = writeFile(new File(tempBase, "outside.txt"), "outside\n");
        Files.createSymbolicLink(new File(staging2, "link.txt").toPath(), outside.toPath());
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer2.install(manifest("good"), staging2);
            }
        }, RuntimeManifestException.Code.SYMLINK, "安全：staging 里符号链接 → SYMLINK");
        TestSupport.check(installer2.layout().currentVersion() == null, "安全：拒绝符号链接后未安装");
    }

    private static void testBadDigest() throws Exception {
        File root = newRoot("digest");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("bad-digest"), stage("good", "digest-stage"));
            }
        }, RuntimeManifestException.Code.TREE_DIGEST_MISMATCH, "安全：清单 treeDigest 被改 → 拒绝");
    }

    private static void testSchemaAbiVersion() throws Exception {
        final RuntimeInstaller installer = new RuntimeInstaller(newRoot("meta"), ABI, SDK);
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("bad-schema"), stage("good", "meta-1"));
            }
        }, RuntimeManifestException.Code.UNSUPPORTED_SCHEMA, "元数据：schemaVersion 2 → UNSUPPORTED_SCHEMA");
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("abi-mismatch"), stage("good", "meta-2"));
            }
        }, RuntimeManifestException.Code.ABI_MISMATCH, "元数据：ABI 不符 → ABI_MISMATCH");
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("bad-version"), stage("good", "meta-3"));
            }
        }, RuntimeManifestException.Code.BAD_VERSION, "元数据：version=../evil → BAD_VERSION");
    }

    private static void testSpaceGuard() throws Exception {
        final RuntimeInstaller installer = new RuntimeInstaller(newRoot("space"), ABI, SDK);
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("no-space"), stage("good", "space-stage"));
            }
        }, RuntimeManifestException.Code.IO, "元数据：requiredFreeBytes 超过可用空间 → IO（拒绝安装）");
    }

    // ---------------- 激活失败 / 回滚 ----------------

    private static void testActivationFailure() throws Exception {
        // 情况 A：目标目录已存在（普通文件占位）→ 明确拒绝，current 不变
        File root = newRoot("activation-conflict");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        installer.install(manifest("good"), stage("good", "act-1"));
        File blocked = installer.layout().versionDir("0.2.2-rc.2");
        writeFile(blocked, "blocked\n");
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("good-v2"), stage("good-v2", "act-2"));
            }
        }, RuntimeManifestException.Code.TARGET_CONFLICT, "激活：目标被占 → TARGET_CONFLICT（拒绝安装）");
        TestSupport.eq("0.2.2-rc.1", installer.layout().currentVersion(),
                "激活：目标冲突时 current 不变（仍是上一版）");
        TestSupport.check(installer.layout().previousVersion() == null,
                "激活：目标冲突不写 previous");
        TestSupport.check(!hasStagingLeftover(root), "激活：目标冲突没有 staging 残留");

        // 情况 B：rename 失败（注入 FileMover）→ ACTIVATION_FAILED，current 仍不变
        final File root2 = newRoot("activation-rename");
        RuntimeInstaller real = new RuntimeInstaller(root2, ABI, SDK);
        real.install(manifest("good"), stage("good", "actb-1"));
        RuntimeInstaller failing = new RuntimeInstaller(root2, ABI, SDK,
                RuntimeInstaller.Ed25519Verifier.noneInstalled(),
                new RuntimeInstaller.FileMover() {
                    @Override
                    public boolean move(File from, File to) {
                        return false; // 模拟"移动到 versions/ 失败"
                    }
                });
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                failing.install(manifest("good-v2"), stage("good-v2", "actb-2"));
            }
        }, RuntimeManifestException.Code.ACTIVATION_FAILED, "激活：rename 失败 → ACTIVATION_FAILED");
        TestSupport.eq("0.2.2-rc.1", failing.layout().currentVersion(),
                "激活：rename 失败不改 current（仍是上一版）");
        TestSupport.check(failing.layout().previousVersion() == null,
                "激活：rename 失败不写 previous");
        TestSupport.check(!hasStagingLeftover(root2), "激活：rename 失败没有 staging 残留");
    }

    private static void testRollback() throws Exception {
        File root = newRoot("rollback");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        installer.install(manifest("good"), stage("good", "rb-1"));
        installer.install(manifest("good-v2"), stage("good-v2", "rb-2"));
        TestSupport.eq("0.2.2-rc.2", installer.layout().currentVersion(), "回滚：安装第二版后 current=v2");
        TestSupport.eq("0.2.2-rc.1", installer.layout().previousVersion(), "回滚：previous=v1");

        RuntimeInstaller.RollbackResult first = installer.rollback();
        TestSupport.eq("0.2.2-rc.2", first.from, "回滚：from 是回滚前的 current");
        TestSupport.eq("0.2.2-rc.1", first.to, "回滚：to 是 previous");
        TestSupport.eq("0.2.2-rc.1", installer.layout().currentVersion(), "回滚：current 变成 v1");
        TestSupport.eq("0.2.2-rc.2", installer.layout().previousVersion(), "回滚：previous 变成 v2");
        TestSupport.check(installer.verifyInstalledDir(installer.layout().currentDir()),
                "回滚：回滚后的版本目录仍可复核");

        RuntimeInstaller.RollbackResult second = installer.rollback();
        TestSupport.eq("0.2.2-rc.2", installer.layout().currentVersion(),
                "回滚：再次回滚可切回 v2（可逆）");

        File singleRoot = newRoot("rollback-single");
        RuntimeInstaller single = new RuntimeInstaller(singleRoot, ABI, SDK);
        single.install(manifest("good"), stage("good", "rb-single"));
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                single.rollback();
            }
        }, RuntimeManifestException.Code.ROLLBACK_UNAVAILABLE, "回滚：只有一版 → ROLLBACK_UNAVAILABLE");
        TestSupport.eq("0.2.2-rc.1", single.layout().currentVersion(), "回滚：失败时 current 不变");
    }

    // ---------------- 崩溃清理 ----------------

    private static void testCleanupStale() throws Exception {
        File root = newRoot("cleanup");
        RuntimeInstaller installer = new RuntimeInstaller(root, ABI, SDK);
        installer.install(manifest("good"), stage("good", "clean-1"));
        installer.install(manifest("good-v2"), stage("good-v2", "clean-2"));
        // 模拟"切 current 后崩溃/版本目录被外部删掉"
        deleteRecursively(installer.layout().versionDir("0.2.2-rc.2"));
        writeFile(new File(root, RuntimeLayout.CURRENT + RuntimeLayout.TMP_PREFIX + "dead"), "x");
        File stagingLeftover = new File(root, RuntimeLayout.STAGING_PREFIX + "dead");
        stagingLeftover.mkdirs();
        File incomplete = new File(installer.layout().versionsDir(), "9.9.9");
        incomplete.mkdirs();

        RuntimeInstaller.CleanupReport report = installer.cleanupStale();
        TestSupport.eq("0.2.2-rc.1", report.recoveredCurrent,
                "清理：current 指向缺失版本时用 previous 恢复");
        TestSupport.eq("0.2.2-rc.1", installer.layout().currentVersion(), "清理：恢复后的 current 正确");
        TestSupport.check(installer.layout().previousVersion() == null, "清理：恢复后 previous 被清空");
        TestSupport.check(!stagingLeftover.exists(), "清理：残留 .staging-* 被删");
        TestSupport.check(!new File(root, RuntimeLayout.CURRENT + RuntimeLayout.TMP_PREFIX + "dead").exists(),
                "清理：残留指针临时文件被删");
        TestSupport.check(!incomplete.exists(), "清理：没有 payload.json 的残缺版本被删");
        TestSupport.check(report.removedStaging >= 1, "清理：报告统计 staging 删除数");
        TestSupport.check(report.removedIncompleteVersions >= 1, "清理：报告统计残缺版本删除数");
    }

    // ---------------- 网络 manifest 必须拒绝 ----------------

    private static void testOnlineRejected() throws Exception {
        final RuntimeInstaller installer = new RuntimeInstaller(newRoot("online"), ABI, SDK);
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("online-unsigned"), stage("good", "online-1"));
            }
        }, RuntimeManifestException.Code.ONLINE_SIGNATURE_REQUIRED,
                "online：无签名网络 manifest 被拒绝（不跳过验签）");
        expectCode(new Action() {
            @Override
            public void run() throws Exception {
                installer.install(manifest("online-signed"), stage("good", "online-2"));
            }
        }, RuntimeManifestException.Code.ONLINE_SIGNATURE_REQUIRED,
                "online：有签名但本机无内置公钥 → 拒绝（没有签名产物）");
        TestSupport.check(installer.layout().currentVersion() == null, "online：拒绝后没有安装任何版本");
    }

    // ---------------- manifest 内部规则 ----------------

    private static void testManifestEntryRules() throws Exception {
        String goodJson = readText(manifest("good"));
        // entry 不在 files 里
        Object parsed = Json.parse(goodJson);
        com.aifenduan.dshfull.json.Json.asObject(parsed);
        String withoutEntry = goodJson.replace("\"path\": \"bin/dsh\",", "\"path\": \"bin/other\",");
        expectManifestCode(withoutEntry, RuntimeManifestException.Code.ENTRY_MISSING,
                "清单：entry 不在 files 里 → ENTRY_MISSING");
        // requiredFiles 不在 files 里
        String badRequired = goodJson.replace("\"requiredFiles\": [", "\"requiredFiles\": [\"nope/missing\", ");
        expectManifestCode(badRequired, RuntimeManifestException.Code.REQUIRED_FILE_MISSING,
                "清单：requiredFiles 不在 files 里 → REQUIRED_FILE_MISSING");
        // 重复路径
        String dup = goodJson.replace("\"files\": [",
                "\"files\": [{\"path\": \"bin/dsh\", \"size\": 1, \"sha256\": \"" + zeros(64) + "\"},");
        expectManifestCode(dup, RuntimeManifestException.Code.DUPLICATE_PATH,
                "清单：重复路径 → DUPLICATE_PATH");
    }

    private static void expectManifestCode(String json, RuntimeManifestException.Code code, String label) {
        try {
            RuntimeManifest.parse(json, "<test>");
            TestSupport.check(false, label + "（没有抛异常）");
        } catch (RuntimeManifestException e) {
            TestSupport.eq(code.name(), e.code.name(), label);
        }
    }

    // ---------------- 工具 ----------------

    private interface Action {
        void run() throws Exception;
    }

    private static void expectCode(Action action, RuntimeManifestException.Code code, String label) {
        try {
            action.run();
            TestSupport.check(false, label + "（没有抛异常）");
        } catch (RuntimeManifestException e) {
            TestSupport.eq(code.name(), e.code.name(), label);
        } catch (Exception e) {
            TestSupport.check(false, label + "（抛了非清单异常：" + e + "）");
        }
    }

    private static File manifest(String caseName) {
        return new File(new File(TestSupport.fixturesDir(), "runtime"), caseName + "/manifest.json")
                .getAbsoluteFile();
    }

    private static File newRoot(String name) {
        File root = new File(tempBase, name);
        if (!root.mkdirs() && !root.isDirectory()) {
            throw new IllegalStateException("无法创建测试根目录：" + root);
        }
        return root;
    }

    /** 把 fixture 的 tree/ 复制成可修改的 staging 目录。 */
    private static File stage(String caseName, String stagingName) throws IOException {
        File source = new File(new File(TestSupport.fixturesDir(), "runtime"), caseName + "/tree");
        File target = new File(tempBase, stagingName);
        copyTree(source, target);
        return target;
    }

    private static void copyTree(File source, File target) throws IOException {
        if (source.isDirectory()) {
            if (!target.mkdirs() && !target.isDirectory()) {
                throw new IOException("无法创建目录：" + target);
            }
            File[] children = source.listFiles();
            if (children != null) {
                for (File child : children) {
                    copyTree(child, new File(target, child.getName()));
                }
            }
            return;
        }
        FileInputStream in = new FileInputStream(source);
        FileOutputStream out = new FileOutputStream(target);
        try {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static File writeFile(File file, String content) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("无法创建目录：" + parent);
        }
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(content.getBytes("UTF-8"));
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
        return file;
    }

    /** 同长度内容替换：大小不变，只有哈希变（用于精确验证 HASH_MISMATCH）。 */
    private static void tamperSameSize(File file) throws IOException {
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "rw");
        try {
            long length = raf.length();
            if (length == 0) {
                throw new IOException("文件为空，无法等长篡改：" + file);
            }
            raf.seek(length - 1);
            int last = raf.read();
            raf.seek(length - 1);
            raf.write(last == 'Z' ? 'Y' : 'Z');
        } finally {
            try {
                raf.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String readText(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String zeros(int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append('0');
        }
        return sb.toString();
    }

    private static boolean hasStagingLeftover(File root) {
        File[] children = root.listFiles();
        if (children == null) {
            return false;
        }
        for (File child : children) {
            if (child.getName().startsWith(RuntimeLayout.STAGING_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
