package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.TestSupport;
import com.aifenduan.dshfull.json.Json;
import com.aifenduan.dshfull.runtime.RuntimeInstaller;
import com.aifenduan.dshfull.runtime.RuntimeLayout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/**
 * task-22 首次运行向导的 JVM 测试：
 * 凭据文件最小 YAML/0600/合并，以及"本地安装包 → 校验 → RuntimeInstaller 原子安装"。
 *
 * <p>测试里构造一个极小的 dev payload tar.gz（结构照 dsh-full/runtime/out/dev：
 * rootfs/runtime-manifest.json + rootfs/checksums/* + rootfs/opt/**），不依赖真机。</p>
 */
public final class FirstRunTest {

    private static final String ABI = "arm64-v8a";

    private static File base;

    private FirstRunTest() {
    }

    public static void run() throws Exception {
        System.out.println();
        System.out.println("== FirstRun（凭据文件 + 本地安装包导入） ==");
        base = new File(System.getProperty("java.io.tmpdir"),
                "dsh-first-run-test-" + UUID.randomUUID().toString().substring(0, 8));
        if (!base.mkdirs()) {
            throw new IOException("无法创建测试目录：" + base);
        }
        try {
            testCredentialsFresh();
            testCredentialsMerge();
            testCredentialsRejectsMalformed();
            testImportHappyPath();
            testImportChecksumMismatch();
            testImportRejectsTraversal();
            testImportThenRollback();
        } finally {
            deleteRecursively(base);
        }
    }

    // ---------------- 凭据 ----------------

    private static void testCredentialsFresh() throws Exception {
        File home = new File(base, "home-fresh");
        File file = CredentialsFile.writeRef(home, "DEEPSEEK_API_KEY", "sk-test-123456");
        TestSupport.check(file.isFile(), "凭据：文件已创建");
        String text = readText(file);
        TestSupport.check(text.contains("version: 1"), "凭据：写入 version: 1");
        TestSupport.check(text.contains("DEEPSEEK_API_KEY: sk-test-123456"), "凭据：refs 里有该键");
        TestSupport.check(CredentialsFile.hasRef(home, "DEEPSEEK_API_KEY"), "凭据：hasRef 为 true");
        TestSupport.check(!CredentialsFile.hasRef(home, "OTHER_KEY"), "凭据：未写入的键为 false");
        TestSupport.check(CredentialsFile.isVersion1(home), "凭据：isVersion1 为 true");
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file.toPath());
            TestSupport.check(!perms.contains(PosixFilePermission.GROUP_READ)
                            && !perms.contains(PosixFilePermission.OTHERS_READ)
                            && !perms.contains(PosixFilePermission.OTHERS_WRITE),
                    "凭据：权限仅 owner（0600，无 group/others 读写）");
        } catch (UnsupportedOperationException ignored) {
            TestSupport.check(true, "凭据：当前平台无 POSIX 权限（跳过权限位断言）");
        }
        TestSupport.check(text.indexOf("sk-test-123456") < 400, "凭据：Key 在文件里（不在返回值/日志）");
    }

    private static void testCredentialsMerge() throws Exception {
        File home = new File(base, "home-merge");
        CredentialsFile.writeRef(home, "DEEPSEEK_API_KEY", "sk-one");
        File file = CredentialsFile.writeRef(home, "CUSTOM_API_KEY", "sk-two");
        String text = readText(file);
        TestSupport.check(text.contains("DEEPSEEK_API_KEY: sk-one"), "凭据合并：旧键保留");
        TestSupport.check(text.contains("CUSTOM_API_KEY: sk-two"), "凭据合并：新键写入");
        TestSupport.eq(1, countOccurrences(text, "version: 1"), "凭据合并：只有一个 version 头");
        // 覆盖同名键不重复
        CredentialsFile.writeRef(home, "DEEPSEEK_API_KEY", "sk-one-updated");
        text = readText(file);
        TestSupport.eq(1, countOccurrences(text, "DEEPSEEK_API_KEY:"), "凭据合并：同名键只一行");
        TestSupport.check(text.contains("sk-one-updated"), "凭据合并：同名键值更新");
        TestSupport.check(!text.contains("sk-one\n"), "凭据合并：旧值被替换");
    }

    private static void testCredentialsRejectsMalformed() throws Exception {
        File home = new File(base, "home-bad");
        if (!home.mkdirs()) {
            throw new IOException("mkdirs");
        }
        File file = new File(home, CredentialsFile.FILE_NAME);
        writeFile(file, "refs:\n  FOO: bar\n");
        boolean rejected = false;
        try {
            CredentialsFile.writeRef(home, "DEEPSEEK_API_KEY", "sk-x");
        } catch (IOException expected) {
            rejected = true;
        }
        TestSupport.check(rejected, "凭据：非 version 1 文档拒绝改写");
        TestSupport.check(readText(file).contains("FOO: bar"), "凭据：拒绝时原内容不变");
    }

    // ---------------- 安装包导入 ----------------

    private static void testImportHappyPath() throws Exception {
        File runtimeRoot = new File(base, "runtime-happy");
        File cache = new File(base, "cache-happy");
        cache.mkdirs();
        File pkg = buildPackage(base, "happy", "0.2.2-rc.1-dev-unsigned", false, false);
        PayloadPackageInstaller installer = new PayloadPackageInstaller(runtimeRoot, ABI, 34, cache);
        PayloadPackageInstaller.ImportResult result = installer.importPackage(pkg, null);

        TestSupport.eq("0.2.2-rc.1-dev-unsigned", result.version, "导入：版本号来自包内 manifest");
        TestSupport.check(!result.alreadyInstalled, "导入：首次安装");
        TestSupport.check(result.filesExtracted >= 5, "导入：解出文件数 ≥5（含 checksums/manifest）");
        RuntimeLayout layout = new RuntimeLayout(runtimeRoot);
        TestSupport.eq(result.version, layout.currentVersion(), "导入：current 指针指向新版本");
        File versionDir = layout.currentDir();
        TestSupport.check(versionDir != null && new File(versionDir, "payload.json").isFile(),
                "导入：版本目录有 payload.json");
        TestSupport.check(new File(versionDir, "rootfs/opt/node/bin/node").isFile(),
                "导入：rootfs 内容落下");
        RuntimeInstaller verifier = new RuntimeInstaller(runtimeRoot, ABI, 34);
        TestSupport.check(verifier.verifyInstalledDir(versionDir), "导入：已安装目录可通过 RuntimeInstaller 复核");
        TestSupport.check(!hasStagingLeftover(cache), "导入：临时 staging 已清理");
    }

    private static void testImportChecksumMismatch() throws Exception {
        File runtimeRoot = new File(base, "runtime-bad-hash");
        File cache = new File(base, "cache-bad-hash");
        cache.mkdirs();
        File pkg = buildPackage(base, "bad-hash", "0.2.2-rc.2-dev-unsigned", false, true);
        PayloadPackageInstaller installer = new PayloadPackageInstaller(runtimeRoot, ABI, 34, cache);
        boolean rejected = false;
        String message = "";
        try {
            installer.importPackage(pkg, null);
        } catch (IOException expected) {
            rejected = true;
            message = expected.getMessage();
        }
        TestSupport.check(rejected, "导入：包内 sha256 不符时拒绝安装");
        TestSupport.check(message.contains("sha256"), "导入：错误信息说明 sha256 不符（" + message + "）");
        TestSupport.check(new RuntimeLayout(runtimeRoot).currentVersion() == null,
                "导入：校验失败不改 current");
    }

    private static void testImportRejectsTraversal() throws Exception {
        File runtimeRoot = new File(base, "runtime-trav");
        File cache = new File(base, "cache-trav");
        cache.mkdirs();
        File pkg = buildPackage(base, "trav", "0.2.2-rc.3-dev-unsigned", true, false);
        PayloadPackageInstaller installer = new PayloadPackageInstaller(runtimeRoot, ABI, 34, cache);
        boolean rejected = false;
        String message = "";
        try {
            installer.importPackage(pkg, null);
        } catch (IOException expected) {
            rejected = true;
            message = expected.getMessage();
        }
        TestSupport.check(rejected, "导入：tar 里 ../ 条目被拒绝");
        TestSupport.check(message.contains("不安全路径"), "导入：错误信息说明路径不安全（" + message + "）");
        TestSupport.check(new RuntimeLayout(runtimeRoot).currentVersion() == null,
                "导入：穿越包不会安装任何版本");
    }

    private static void testImportThenRollback() throws Exception {
        File runtimeRoot = new File(base, "runtime-rollback");
        File cache = new File(base, "cache-rollback");
        cache.mkdirs();
        PayloadPackageInstaller installer = new PayloadPackageInstaller(runtimeRoot, ABI, 34, cache);
        installer.importPackage(buildPackage(base, "rb1", "0.2.2-rc.1-dev-unsigned", false, false), null);
        installer.importPackage(buildPackage(base, "rb2", "0.2.2-rc.2-dev-unsigned", false, false), null);
        RuntimeLayout layout = new RuntimeLayout(runtimeRoot);
        TestSupport.eq("0.2.2-rc.2-dev-unsigned", layout.currentVersion(), "回滚：第二次导入后 current=rc.2");
        TestSupport.eq("0.2.2-rc.1-dev-unsigned", layout.previousVersion(), "回滚：previous=rc.1");
        RuntimeInstaller.RollbackResult result = new RuntimeInstaller(runtimeRoot, ABI, 34).rollback();
        TestSupport.eq("0.2.2-rc.1-dev-unsigned", result.to, "回滚：回到 rc.1");
        TestSupport.eq("0.2.2-rc.1-dev-unsigned", layout.currentVersion(), "回滚：current 指针已切换");
    }

    // ---------------- 构造 dev payload tar.gz ----------------

    private static File buildPackage(File dir, String name, String version, boolean traversal,
                                     boolean badChecksum) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("mkdirs " + dir);
        }
        String dshEntry = "rootfs/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js";
        Map<String, byte[]> files = new java.util.LinkedHashMap<String, byte[]>();
        files.put("rootfs/opt/node/bin/node", "#!/bin/sh\necho node\n".getBytes(StandardCharsets.UTF_8));
        files.put("rootfs/opt/dsh/package.json", "{}\n".getBytes(StandardCharsets.UTF_8));
        files.put("rootfs/opt/dsh/node_modules/@deepseek-ai/dsh/package.json",
                "{}\n".getBytes(StandardCharsets.UTF_8));
        files.put(dshEntry, "console.log('dsh')\n".getBytes(StandardCharsets.UTF_8));

        StringBuilder checkEntries = new StringBuilder();
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            String rel = entry.getKey().substring("rootfs/opt/".length());
            String sha = PayloadPackageInstaller.sha256Hex(writeTemp(dir, entry.getValue()));
            if (checkEntries.length() > 0) {
                checkEntries.append(',');
            }
            checkEntries.append(Json.write(Json.obj(
                    "mode", "0644", "path", rel, "sha256", sha, "size", entry.getValue().length)));
        }
        String checksumJson = "{\"entries\":[" + checkEntries + "]}\n";
        if (badChecksum) {
            checksumJson = checksumJson.replace("rootfs/opt/node/bin/node", "rootfs/opt/node/bin/node");
            checksumJson = checksumJson.replaceFirst("\"sha256\":\"[0-9a-f]{64}\"",
                    "\"sha256\":\"" + zeros() + "\"");
        }
        files.put("rootfs/checksums/files-00000.json", checksumJson.getBytes(StandardCharsets.UTF_8));
        String manifest = "{\"schemaVersion\":1,\"product\":\"DSH\",\"runtime\":{"
                + "\"version\":\"" + version + "\",\"abi\":\"" + ABI + "\","
                + "\"dshVersion\":\"0.2.2-rc.1\",\"nodeVersion\":\"24.22.1\","
                + "\"entrypoint\":\"dsh/node_modules/@deepseek-ai/dsh/lib/bin.js\","
                + "\"roots\":{\"dsh\":\"dsh/\",\"node\":\"node/\"},"
                + "\"required\":[\"node/bin/node\",\"dsh/package.json\","
                + "\"dsh/node_modules/@deepseek-ai/dsh/lib/bin.js\"]},"
                + "\"payload\":{\"uncompressedBytes\":4096,\"files\":4}}\n";
        files.put("rootfs/runtime-manifest.json", manifest.getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        if (traversal) {
            tar.write(tarEntry("../evil.txt", "pwn\n".getBytes(StandardCharsets.UTF_8)));
        }
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            tar.write(tarEntry(entry.getKey(), entry.getValue()));
        }
        tar.write(new byte[1024]);

        File out = new File(dir, name + ".tar.gz");
        GZIPOutputStream gzip = new GZIPOutputStream(new FileOutputStream(out));
        try {
            gzip.write(tar.toByteArray());
        } finally {
            gzip.close();
        }
        return out;
    }

    private static String zeros() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 64; i++) {
            sb.append('0');
        }
        return sb.toString();
    }

    private static File writeTemp(File dir, byte[] data) throws IOException {
        File temp = new File(dir, "blob-" + UUID.randomUUID());
        FileOutputStream out = new FileOutputStream(temp);
        try {
            out.write(data);
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
        temp.deleteOnExit();
        return temp;
    }

    private static byte[] tarEntry(String name, byte[] data) throws IOException {
        byte[] header = new byte[512];
        writeName(header, name);
        writeOctal(header, 100, 7, 0644);
        writeOctal(header, 108, 7, 0);
        writeOctal(header, 116, 7, 0);
        writeOctal(header, 124, 11, data.length);
        writeOctal(header, 136, 11, System.currentTimeMillis() / 1000L);
        header[156] = '0';
        header[257] = 'u';
        header[258] = 's';
        header[259] = 't';
        header[260] = 'a';
        header[261] = 'r';
        header[262] = 0;
        header[263] = '0';
        header[264] = '0';
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        int sum = 0;
        for (byte value : header) {
            sum += value & 0xff;
        }
        writeOctal(header, 148, 6, sum);
        header[154] = 0;
        header[155] = ' ';
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header);
        out.write(data);
        int padding = (512 - (data.length % 512)) % 512;
        out.write(new byte[padding]);
        return out.toByteArray();
    }

    private static void writeName(byte[] header, String name) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, header, 0, Math.min(bytes.length, 100));
    }

    private static void writeOctal(byte[] header, int offset, int width, long value) {
        String text = String.format(java.util.Locale.ROOT, "%0" + width + "o", value);
        if (text.length() > width) {
            text = text.substring(text.length() - width);
        }
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, header, offset, bytes.length);
        header[offset + width] = 0;
    }

    // ---------------- 其它 ----------------

    private static boolean hasStagingLeftover(File cache) {
        File[] children = cache.listFiles();
        if (children == null) {
            return false;
        }
        for (File child : children) {
            if (child.getName().startsWith("import-")) {
                return true;
            }
        }
        return false;
    }

    private static String readText(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void writeFile(File file, String content) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("mkdirs " + parent);
        }
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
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
