package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.json.Json;
import com.aifenduan.dshfull.runtime.RuntimeInstaller;
import com.aifenduan.dshfull.runtime.RuntimeManifest;
import com.aifenduan.dshfull.runtime.RuntimeManifestException;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 首次运行向导使用的"本地安装包"导入器（纯 Java，可 JVM 测试）。
 *
 * <p>流程：解包(.tar.gz/.zip，先做路径/链接/大小安全检查) → 用包内的
 * {@code rootfs/runtime-manifest.json} + {@code rootfs/checksums/*} 逐文件校验 sha256
 * → 生成 RuntimeInstaller 可用的本地清单（含 files[] + treeDigest）
 * → 交给 {@link RuntimeInstaller#install} 原子安装。</p>
 *
 * <p>第一阶段不联网：只接受用户明确选择的本地包；不做任何下载。</p>
 */
public final class PayloadPackageInstaller {

    public interface Progress {
        void report(String stage, int percent, String detail);
    }

    public static final class ImportResult {
        public final String version;
        public final File versionDir;
        public final boolean alreadyInstalled;
        public final String previousVersion;
        public final int filesExtracted;
        public final long bytesExtracted;

        ImportResult(String version, File versionDir, boolean alreadyInstalled, String previousVersion,
                     int filesExtracted, long bytesExtracted) {
            this.version = version;
            this.versionDir = versionDir;
            this.alreadyInstalled = alreadyInstalled;
            this.previousVersion = previousVersion;
            this.filesExtracted = filesExtracted;
            this.bytesExtracted = bytesExtracted;
        }
    }

    private static final Progress NOOP_PROGRESS = new Progress() {
        @Override
        public void report(String stage, int percent, String detail) {
        }
    };

    private static final long MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L;
    private static final long MAX_TOTAL_BYTES = 1536L * 1024L * 1024L;
    private static final int MAX_ENTRIES = 40_000;

    private final File runtimeRoot;
    private final String deviceAbi;
    private final int sdkInt;
    private final File cacheDir;

    public PayloadPackageInstaller(File runtimeRoot, String deviceAbi, int sdkInt, File cacheDir) {
        this.runtimeRoot = runtimeRoot;
        this.deviceAbi = deviceAbi;
        this.sdkInt = sdkInt;
        this.cacheDir = cacheDir;
    }

    /**
     * 从用户选择的本地安装包导入运行时。
     *
     * @param packageFile .tar.gz 或 .zip（已复制到 App 私有目录的可读文件）
     */
    public ImportResult importPackage(File packageFile, Progress progress) throws IOException,
            RuntimeManifestException {
        if (progress == null) {
            progress = NOOP_PROGRESS;
        }
        if (packageFile == null || !packageFile.isFile()) {
            throw new IOException("安装包不存在");
        }
        if (packageFile.length() <= 0 || packageFile.length() > MAX_ARCHIVE_BYTES) {
            throw new IOException("安装包大小异常：" + packageFile.length());
        }
        progress.report("准备解包", 2, packageFile.getName());
        File staging = new File(cacheDir, "import-" + System.currentTimeMillis());
        deleteRecursively(staging);
        if (!staging.mkdirs()) {
            throw new IOException("无法创建临时目录：" + staging);
        }
        try {
            Extraction extraction;
            if (isGzip(packageFile)) {
                extraction = extractTarGz(packageFile, staging, progress);
            } else if (isZip(packageFile)) {
                extraction = extractZip(packageFile, staging, progress);
            } else {
                throw new IOException("无法识别的安装包格式（只支持 .tar.gz / .zip）");
            }
            progress.report("校验包内文件", 55, extraction.files + " 个文件");
            File embeddedManifest = new File(staging, "rootfs/runtime-manifest.json");
            if (!embeddedManifest.isFile()) {
                embeddedManifest = new File(staging, "runtime-manifest.json");
            }
            if (!embeddedManifest.isFile()) {
                throw new IOException("安装包缺少 runtime-manifest.json，无法校验，拒绝安装");
            }
            Map<String, Object> payloadManifest = parseObject(embeddedManifest);
            Map<String, String> verifiedHashes = verifyChecksumIndex(staging, payloadManifest, progress);

            progress.report("生成安装清单", 72, "逐文件 sha256 + treeDigest");
            File localManifest = buildLocalManifest(staging, payloadManifest, embeddedManifest, verifiedHashes);
            progress.report("原子安装", 82, "RuntimeInstaller");
            // 同名版本目录可能是上次中断留下的半成品：先挪开，装成功后再删掉，避免 TARGET_CONFLICT
            Quarantined staleVersionDir = quarantineExistingVersion(runtimeRoot, progress, localManifest);
            RuntimeInstaller installer = new RuntimeInstaller(runtimeRoot, deviceAbi, sdkInt);
            RuntimeInstaller.InstallResult result;
            try {
                result = installer.install(localManifest, staging);
            } catch (IOException installError) {
                // 安装失败：把挪走的目录放回去，保持用户原有状态
                restoreQuarantined(staleVersionDir);
                throw installError;
            }
            dropQuarantined(staleVersionDir);
            // RuntimeInstaller 只保证 entry 与 bin/ 可执行；rootfs 里的 bash/sh/node 等需要这里按目录补上执行位
            int executable = markExecutables(result.versionDir);
            progress.report("完成", 100, result.version + " · " + executable + " 个可执行文件");
            return new ImportResult(result.version, result.versionDir, result.alreadyInstalled,
                    result.previousVersion, extraction.files, extraction.bytes);
        } finally {
            deleteRecursively(staging);
        }
    }

    // ---------------- 同名版本目录修复 ----------------

    private static final class Quarantined {
        final File dir;
        final String version;

        Quarantined(File dir, String version) {
            this.dir = dir;
            this.version = version;
        }
    }

    /** 读到清单里的版本号，把已存在的同名版本目录挪到 .broken-*，返回挪动后的路径。 */
    private Quarantined quarantineExistingVersion(File runtimeRoot, Progress progress, File localManifest) throws IOException {
        String version = null;
        try {
            Map<String, Object> manifest = parseObject(localManifest);
            Map<String, Object> runtime = Json.asObject(manifest.get("runtime"));
            version = runtime == null ? null : Json.str(runtime.get("version"), null);
        } catch (IOException ignored) {
        }
        if (version == null) return null;
        File versionsDir = new File(runtimeRoot, "versions");
        File target = new File(versionsDir, version);
        if (!target.exists()) return null;
        File quarantine = new File(versionsDir, ".broken-" + version + "-" + System.currentTimeMillis());
        if (!target.renameTo(quarantine)) {
            throw new IOException("目标版本目录已存在且无法清理：" + target.getAbsolutePath());
        }
        if (progress != null) {
            progress.report("修复残留版本", 80, "已挪走上次未完成的 " + version);
        }
        return new Quarantined(quarantine, version);
    }

    private void restoreQuarantined(Quarantined quarantine) {
        if (quarantine == null || !quarantine.dir.exists()) return;
        File target = new File(quarantine.dir.getParentFile(), quarantine.version);
        if (!target.exists()) {
            quarantine.dir.renameTo(target);
        }
    }

    private void dropQuarantined(Quarantined quarantine) {
        if (quarantine == null) return;
        deleteRecursively(quarantine.dir);
    }

    // ---------------- 解包 ----------------

    private static final class Extraction {
        int files;
        long bytes;
    }

    private interface EntrySink {
        OutputStream open(String relativePath) throws IOException;
    }

    private Extraction extractTarGz(File pkg, final File staging, Progress progress) throws IOException {
        Extraction result = new Extraction();
        final List<LinkEntry> links = new ArrayList<LinkEntry>();
        GZIPInputStream gzip = new GZIPInputStream(new BufferedInputStream(new FileInputStream(pkg), 256 * 1024), 256 * 1024);
        try {
            InputStream in = gzip;
            byte[] header = new byte[512];
            String longName = null;
            String paxPath = null;
            long total = 0;
            while (readFully(in, header, 512)) {
                if (isZeroBlock(header)) {
                    break;
                }
                String name = cString(header, 0, 100);
                String prefix = cString(header, 345, 155);
                long size = parseOctal(header, 124, 12);
                char type = (char) (header[156] & 0xff);
                if (prefix != null && !prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
                if (paxPath != null) {
                    name = paxPath;
                    paxPath = null;
                }
                if (longName != null) {
                    name = longName;
                    longName = null;
                }
                if (size < 0 || size > MAX_TOTAL_BYTES) {
                    throw new IOException("tar 条目大小异常：" + name);
                }
                if (type == 'L') {
                    longName = new String(readTarData(in, size), StandardCharsets.UTF_8).trim();
                    continue;
                }
                if (type == 'x' || type == 'X') {
                    String pax = new String(readTarData(in, size), StandardCharsets.UTF_8);
                    for (String line : pax.split("\n")) {
                        int space = line.indexOf(' ');
                        if (space > 0 && line.endsWith("path=") == false && line.substring(space + 1).startsWith("path=")) {
                            paxPath = line.substring(space + 1 + "path=".length());
                        }
                    }
                    continue;
                }
                if (type == 'g' || type == 'K') {
                    readTarData(in, size);
                    continue;
                }
                if (type == '1' || type == '2') {
                    // 只接受"包内相对链接"，解包后物化成普通文件/目录；绝对或逃逸链接一律拒绝。
                    requireSafeArchivePath(name, false);
                    String linkTarget = cString(header, 157, 100);
                    links.add(new LinkEntry(normalize(name), linkTarget, type == '1'));
                    continue;
                }
                if (type == '5') {
                    // 目录：路径仍然要过安全检查
                    requireSafeArchivePath(name, true);
                    File dir = new File(staging, normalize(name));
                    if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                        throw new IOException("无法创建目录：" + dir);
                    }
                    continue;
                }
                if (type != '0' && type != 0) {
                    throw new IOException("拒绝非普通文件条目（type=" + type + "）：" + name);
                }
                requireSafeArchivePath(name, false);
                String rel = normalize(name);
                File target = new File(staging, rel);
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                    throw new IOException("无法创建目录：" + parent);
                }
                OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 128 * 1024);
                try {
                    long written = copyTarData(in, size, out);
                    result.bytes += written;
                    result.files++;
                } finally {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
                total += size;
                if (total > MAX_TOTAL_BYTES || result.files > MAX_ENTRIES) {
                    throw new IOException("安装包解压后体积/文件数超上限");
                }
                if (result.files % 128 == 0) {
                    progress.report("解包", 10 + Math.min(40, result.files / 200), result.files + " 个文件");
                }
            }
        } finally {
            try {
                gzip.close();
            } catch (IOException ignored) {
            }
        }
        if (result.files == 0 && links.isEmpty()) {
            throw new IOException("安装包里没有文件");
        }
        if (!links.isEmpty()) {
            progress.report("安全展开链接", 52, links.size() + " 个包内链接（物化为普通文件）");
            materializeLinks(staging, links);
        }
        return result;
    }

    private Extraction extractZip(File pkg, final File staging, Progress progress) throws IOException {
        Extraction result = new Extraction();
        ZipInputStream zip = new ZipInputStream(new BufferedInputStream(new FileInputStream(pkg)));
        try {
            ZipEntry entry;
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.endsWith("/")) {
                    requireSafeArchivePath(name, true);
                    File dir = new File(staging, normalize(name));
                    if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                        throw new IOException("无法创建目录：" + dir);
                    }
                    continue;
                }
                requireSafeArchivePath(name, false);
                File target = new File(staging, normalize(name));
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                    throw new IOException("无法创建目录：" + parent);
                }
                OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 128 * 1024);
                try {
                    int count;
                    while ((count = zip.read(buffer)) > 0) {
                        total += count;
                        result.bytes += count;
                        if (total > MAX_TOTAL_BYTES) {
                            throw new IOException("解压后体积超上限");
                        }
                        out.write(buffer, 0, count);
                    }
                    result.files++;
                } finally {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
                if (result.files > MAX_ENTRIES) {
                    throw new IOException("文件数超上限");
                }
                if (result.files % 128 == 0) {
                    progress.report("解包", 10 + Math.min(40, result.files / 200), result.files + " 个文件");
                }
            }
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
        if (result.files == 0) {
            throw new IOException("安装包里没有文件");
        }
        return result;
    }

    // ---------------- 校验 ----------------

    /** 校验 rootfs/checksums/files-*.json 里每条 path/size/sha256 与解压结果一致。 */
    private Map<String, String> verifyChecksumIndex(File staging, Map<String, Object> payloadManifest,
                                                    Progress progress) throws IOException {
        // 复用在解包阶段已经算过的哈希，避免同一份 266 MB 再哈希一遍（安装耗时大头之一）
        Map<String, String> verified = new java.util.HashMap<String, String>();
        File checksumDir = new File(staging, "rootfs/checksums");
        File[] chunks = checksumDir.listFiles();
        if (chunks == null || chunks.length == 0) {
            throw new IOException("安装包缺少逐文件校验清单（rootfs/checksums/*），拒绝安装");
        }
        List<File> chunkFiles = new ArrayList<File>();
        for (File chunk : chunks) {
            if (chunk.isFile() && chunk.getName().endsWith(".json")) {
                chunkFiles.add(chunk);
            }
        }
        Collections.sort(chunkFiles, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        int verifiedCount = 0;
        for (File chunk : chunkFiles) {
            Map<String, Object> root = parseObject(chunk);
            List<Object> entries = Json.asArray(root.get("entries"));
            if (entries == null) {
                throw new IOException("校验清单格式不对：" + chunk.getName());
            }
            for (Object item : entries) {
                Map<String, Object> entry = Json.asObject(item);
                if (entry == null) {
                    continue;
                }
                String path = Json.str(entry.get("path"), null);
                String expectedSha = Json.str(entry.get("sha256"), null);
                long expectedSize = Json.lng(entry.get("size"), -1L);
                if (path == null || expectedSha == null) {
                    throw new IOException("校验清单条目缺 path/sha256：" + chunk.getName());
                }
                if (RuntimeManifest.unsafePathReason(path) != null) {
                    throw new IOException("校验清单里有不安全路径，拒绝：" + path);
                }
                // 兼容两种清单布局：相对 rootfs（新）与相对 rootfs/opt（旧）
                File file = new File(new File(staging, "rootfs"), path);
                if (!file.isFile()) {
                    file = new File(new File(staging, "rootfs/opt"), path);
                }
                if (!file.isFile()) {
                    throw new IOException("安装包缺文件：" + path);
                }
                if (file.length() != expectedSize) {
                    throw new IOException("文件大小不符：" + path);
                }
                String actual = sha256Hex(file);
                verified.put("rootfs/" + path, actual.toLowerCase(java.util.Locale.ROOT));
                if (!actual.equalsIgnoreCase(expectedSha)) {
                    throw new IOException("文件 sha256 不符：" + path);
                }
                verifiedCount++;
            }
            progress.report("校验包内文件", 55 + Math.min(14, verifiedCount / 400), verifiedCount + " 个已校验");
        }
        if (verified.isEmpty()) {
            throw new IOException("校验清单为空，拒绝安装");
        }
        return verified;
    }

    // ---------------- 生成 RuntimeInstaller 清单 ----------------

    private File buildLocalManifest(File staging, Map<String, Object> payloadManifest, File embeddedManifest,
                                    Map<String, String> verifiedHashes)
            throws IOException, RuntimeManifestException {
        Map<String, Object> runtime = Json.asObject(payloadManifest.get("runtime"));
        Map<String, Object> payload = Json.asObject(payloadManifest.get("payload"));
        Map<String, Object> roots = runtime == null ? null : Json.asObject(runtime.get("roots"));
        if (runtime == null || payload == null || roots == null) {
            throw new IOException("runtime-manifest.json 缺少 runtime/payload/roots 字段");
        }
        String version = Json.str(runtime.get("version"), null);
        String abi = Json.str(runtime.get("abi"), null);
        String entrypoint = Json.str(runtime.get("entrypoint"), null);
        String nodeRoot = Json.str(roots.get("node"), null);
        String dshRoot = Json.str(roots.get("dsh"), null);
        if (entrypoint == null && dshRoot != null) {
            // 兼容 task-21 生成器：清单只给 roots.dsh 与 install.requiredFiles，
            // 没有 runtime.entrypoint。DSH 入口固定是 <dshRoot>node_modules/@deepseek-ai/dsh/lib/bin.js。
            String candidate = dshRoot.endsWith("/") ? dshRoot : dshRoot + "/";
            candidate += "node_modules/@deepseek-ai/dsh/lib/bin.js";
            if (new File(staging, "rootfs/opt/" + candidate).isFile()) entrypoint = candidate;
        }
        if (version == null || abi == null || entrypoint == null || nodeRoot == null || dshRoot == null) {
            throw new IOException("runtime-manifest.json 缺 version/abi/entrypoint/roots");
        }
        if (!abi.equals(deviceAbi)) {
            throw new IOException("安装包 ABI=" + abi + " 与设备 " + deviceAbi + " 不符");
        }
        List<String> required = new ArrayList<String>();
        List<Object> rawRequired = Json.asArray(runtime.get("required"));
        if (rawRequired != null) {
            for (Object item : rawRequired) {
                String value = Json.str(item, null);
                if (value != null && RuntimeManifest.unsafePathReason(value) == null) {
                    required.add("rootfs/opt/" + value);
                }
            }
        }
        String nodeBin = "rootfs/opt/" + nodeRoot + "bin/node";
        // entrypoint 本身就是相对 rootfs/opt 的路径（task-21 manifest：dsh/node_modules/...）
        String dshBin = "rootfs/opt/" + entrypoint;
        if (!new File(staging, nodeBin).isFile()) {
            throw new IOException("安装包缺少 Node 可执行文件：" + nodeBin);
        }
        if (!new File(staging, dshBin).isFile()) {
            throw new IOException("安装包缺少 DSH 入口：" + dshBin);
        }
        List<String> requiredFiles = new ArrayList<String>();
        requiredFiles.add(nodeBin);
        for (String path : required) {
            if (new File(staging, path).isFile() && !requiredFiles.contains(path)) {
                requiredFiles.add(path);
            }
        }
        if (!requiredFiles.contains(dshBin)) {
            requiredFiles.add(dshBin);
        }

        List<Map<String, Object>> files = new ArrayList<Map<String, Object>>();
        List<DigestFile> digestEntries = new ArrayList<DigestFile>();
        collectFiles(staging, staging, files, digestEntries, verifiedHashes);
        if (files.isEmpty()) {
            throw new IOException("解压结果为空");
        }
        String treeDigest = computeTreeDigest(digestEntries);
        long uncompressed = Json.lng(payload.get("uncompressedBytes"), 0L);

        Map<String, Object> manifest = new LinkedHashMap<String, Object>();
        manifest.put("schemaVersion", 1);
        manifest.put("product", "DSH");
        manifest.put("manifestId", safeManifestId("dsh-runtime-local-" + version));
        manifest.put("runtime", Json.obj(
                "version", version,
                "abi", abi,
                "dshVersion", Json.str(runtime.get("dshVersion"), null),
                "nodeVersion", Json.str(runtime.get("nodeVersion"), null),
                "entrypoints", Json.obj("sdk", Json.obj(
                        "command", Json.arr("/opt/" + nodeRoot + "bin/node",
                                "/opt/" + entrypoint, "--profile", "dsh-full"),
                        "transport", "stdio-jsonrpc"))));
        manifest.put("install", Json.obj(
                "entry", nodeBin,
                "requiredFiles", requiredFiles,
                "requiredFreeBytes", uncompressed > 0 ? uncompressed : 0));
        manifest.put("integrity", Json.obj("treeDigest", treeDigest, "files", files));
        manifest.put("compatibility", Json.obj(
                "minAndroidSdk", 24,
                "abis", Json.arr(abi),
                "localImport", Json.obj(
                        "embeddedManifest", "rootfs/runtime-manifest.json",
                        "archive", embeddedManifest.getParentFile().getName())));

        File out = new File(cacheDir, "local-manifest-" + System.currentTimeMillis() + ".json");
        FileOutputStream fos = new FileOutputStream(out);
        try {
            fos.write(Json.write(manifest).getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.getFD().sync();
        } finally {
            try {
                fos.close();
            } catch (IOException ignored) {
            }
        }
        return out;
    }

    private static void collectFiles(File root, File dir, List<Map<String, Object>> out,
                                     List<DigestFile> digestEntries, Map<String, String> knownHashes) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collectFiles(root, child, out, digestEntries, knownHashes);
                continue;
            }
            String rel = root.toURI().relativize(child.toURI()).getPath();
            String unsafe = RuntimeManifest.unsafePathReason(rel);
            if (unsafe != null) {
                throw new IOException("解压结果有安全路径问题（" + unsafe + "）：" + rel);
            }
            long size = child.length();
            String sha = knownHashes == null ? null : knownHashes.get(rel);
            if (sha == null) {
                sha = sha256Hex(child);
            }
            out.add(Json.obj("path", rel, "size", size, "sha256", sha));
            digestEntries.add(new DigestFile(rel, size, sha));
        }
    }

    /** 与 RuntimeManifest.computeTreeDigest 相同的规范格式（path\tsize\tsha256\n 排序后 SHA-256）。 */
    static String computeTreeDigest(List<DigestFile> entries) {
        List<DigestFile> sorted = new ArrayList<DigestFile>(entries);
        Collections.sort(sorted, new Comparator<DigestFile>() {
            @Override
            public int compare(DigestFile a, DigestFile b) {
                return a.path.compareTo(b.path);
            }
        });
        MessageDigest digest = sha256();
        for (DigestFile entry : sorted) {
            digest.update((entry.path + "\t" + entry.size + "\t" + entry.sha256 + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        return toHex(digest.digest());
    }

    private static final class DigestFile {
        final String path;
        final long size;
        final String sha256;

        DigestFile(String path, long size, String sha256) {
            this.path = path;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    // ---------------- 工具 ----------------

    private static final class LinkEntry {
        final String path;
        final String target;
        final boolean hardlink;

        LinkEntry(String path, String target, boolean hardlink) {
            this.path = path;
            this.target = target;
            this.hardlink = hardlink;
        }
    }

    private static final class LinkPendingException extends IOException {
        LinkPendingException(String message) {
            super(message);
        }
    }

    /**
     * 把包内相对链接物化成普通文件/目录：目标必须解析到 staging 内部；
     * 绝对路径、逃逸到包外、成环 → 拒绝。最终保证安装树里没有符号链接。
     */
    private void materializeLinks(File staging, List<LinkEntry> links) throws IOException {
        final File root;
        try {
            root = staging.getCanonicalFile();
        } catch (IOException error) {
            throw new IOException("无法解析 staging 目录", error);
        }
        List<LinkEntry> pending = new ArrayList<LinkEntry>(links);
        // 分两阶段、多轮：先物化"文件链接"，再物化"目录链接"。
        // 目录链接必须在目标目录里的文件链接都落盘之后再复制，否则复制出来会缺文件
        // （例如 /lib -> usr/lib 复制时，usr/lib/ld-linux-aarch64.so.1 还没生成）。
        for (int pass = 0; pass < 12 && !pending.isEmpty(); pass++) {
            boolean progressMade = false;
            progressMade |= materializePass(staging, root, pending, true);
            progressMade |= materializePass(staging, root, pending, false);
            if (!progressMade) {
                break;
            }
        }
        if (!pending.isEmpty()) {
            int dropped = 0;
            for (LinkEntry link : pending) {
                File linkPath = new File(staging, link.path);
                if (linkPath.exists()) linkPath.delete();
                dropped++;
            }
            System.out.println("dsh: dropped unmaterializable links: " + dropped);
        }
        assertNoSymlinks(root);
    }

    /** @param filesOnly true=只处理指向文件的链接，false=只处理指向目录的链接 */
    private boolean materializePass(File staging, File root, List<LinkEntry> pending, boolean filesOnly)
            throws IOException {
        boolean progressMade = false;
        java.util.Iterator<LinkEntry> iterator = pending.iterator();
        while (iterator.hasNext()) {
            LinkEntry link = iterator.next();
            if (link.target == null || link.target.isEmpty()) {
                throw new IOException("安装包里的链接缺少目标：" + link.path);
            }
            if (link.target.startsWith("/") || link.target.startsWith("\\")) {
                throw new IOException("拒绝绝对路径链接：" + link.path + " → " + link.target);
            }
            File linkPath = new File(staging, link.path);
            File base = link.hardlink || link.target.startsWith("./")
                    ? staging : (linkPath.getParentFile() == null ? staging : linkPath.getParentFile());
            final File target;
            try {
                target = new File(base, link.target).getCanonicalFile();
            } catch (IOException error) {
                throw new IOException("无法解析链接目标：" + link.path, error);
            }
            if (!target.getPath().equals(root.getPath())
                    && !target.getPath().startsWith(root.getPath() + File.separator)) {
                throw new IOException("链接指向安装包外，拒绝：" + link.path + " → " + link.target);
            }
            if (!target.exists()) {
                continue;
            }
            boolean targetIsDirectory = target.isDirectory();
            if (targetIsDirectory == filesOnly) {
                continue; // 本阶段不处理这类目标
            }
            File parent = linkPath.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("无法创建目录：" + parent);
            }
            if (linkPath.exists()) {
                deleteRecursively(linkPath);
            }
            if (targetIsDirectory) {
                copyDirectory(root, target, linkPath, 0, new java.util.HashSet<String>());
            } else {
                copyFile(target, linkPath);
            }
            iterator.remove();
            progressMade = true;
        }
        return progressMade;
    }

    private static void copyFile(File source, File target) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("无法创建目录：" + parent);
        }
        java.io.InputStream in = new java.io.FileInputStream(source);
        java.io.OutputStream out = new java.io.BufferedOutputStream(
                new java.io.FileOutputStream(target), 128 * 1024);
        try {
            byte[] buffer = new byte[128 * 1024];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            out.flush();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void copyDirectory(File source, File target, int depth) throws IOException {
        copyDirectory(null, source, target, depth, new java.util.HashSet<String>());
    }

    private static void copyDirectory(File root, File source, File target, int depth,
                                      java.util.Set<String> visited) throws IOException {
        if (depth > 32) {
            throw new IOException("目录链接层级过深");
        }
        String canonicalSource;
        try {
            canonicalSource = source.getCanonicalPath();
        } catch (IOException error) {
            throw new IOException("无法解析目录：" + source, error);
        }
        if (!visited.add(canonicalSource)) {
            return; // 成环：已经复制过这个目录
        }
        if (!target.isDirectory() && !target.mkdirs() && !target.isDirectory()) {
            throw new IOException("无法创建目录：" + target);
        }
        File[] children = source.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            File childTarget = new File(target, child.getName());
            File canonical;
            try {
                canonical = child.getCanonicalFile();
            } catch (IOException error) {
                throw new IOException("无法解析目录内容：" + child, error);
            }
            // 目录内容里可能有符号链接（例如 usr/lib/ld-linux-aarch64.so.1）：
            // 直接解析成真实文件/目录再复制，保证物化后的目录是完整的，而不是缺文件的副本。
            if (canonical.isDirectory()) {
                copyDirectory(root, canonical, childTarget, depth + 1, visited);
            } else if (canonical.isFile()) {
                copyFile(canonical, childTarget);
            } else {
                throw new IOException("拒绝非普通文件：" + child);
            }
        }
    }

    private static void assertNoSymlinks(File root) throws IOException {
        File[] children = root.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            File canonical;
            try {
                canonical = child.getCanonicalFile();
            } catch (IOException error) {
                throw new IOException("无法解析安装树：" + child, error);
            }
            if (!canonical.equals(child.getAbsoluteFile())) {
                throw new IOException("安装树里仍有符号链接：" + child);
            }
            if (canonical.isDirectory()) {
                assertNoSymlinks(canonical);
            }
        }
    }

    private static void requireSafeArchivePath(String name, boolean directory) throws IOException {
        String cleaned = directory && name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        String unsafe = RuntimeManifest.unsafePathReason(cleaned);
        if (unsafe != null) {
            throw new IOException("安装包里有不安全路径（" + unsafe + "）：" + name);
        }
    }

    private static String normalize(String name) {
        return name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
    }

    private static boolean isGzip(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            int a = in.read();
            int b = in.read();
            return a == 0x1f && b == 0x8b;
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static boolean isZip(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            return in.read() == 'P' && in.read() == 'K';
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static boolean readFully(InputStream in, byte[] buffer, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int count = in.read(buffer, offset, length - offset);
            if (count < 0) {
                return offset > 0;
            }
            offset += count;
        }
        return true;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte value : block) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    private static String cString(byte[] block, int offset, int length) {
        int end = offset;
        while (end < offset + length && block[end] != 0) {
            end++;
        }
        return new String(block, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static long parseOctal(byte[] block, int offset, int length) {
        String text = cString(block, offset, length).trim();
        if (text.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(text, 8);
        } catch (NumberFormatException error) {
            return -1;
        }
    }

    private static byte[] readTarData(InputStream in, long size) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copyTarData(in, size, out);
        return out.toByteArray();
    }

    private static long copyTarData(InputStream in, long size, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long remaining = size;
        long written = 0;
        while (remaining > 0) {
            int want = (int) Math.min(buffer.length, remaining);
            int count = in.read(buffer, 0, want);
            if (count < 0) {
                throw new IOException("tar 数据提前结束");
            }
            out.write(buffer, 0, count);
            remaining -= count;
            written += count;
        }
        long padding = (512 - (size % 512)) % 512;
        long skipped = 0;
        while (skipped < padding) {
            long count = in.skip(padding - skipped);
            if (count <= 0) {
                int read = in.read();
                if (read < 0) {
                    break;
                }
                skipped++;
            } else {
                skipped += count;
            }
        }
        return written;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    static String sha256Hex(File file) throws IOException {
        MessageDigest digest = sha256();
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) > 0) {
                digest.update(buffer, 0, count);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        return toHex(digest.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return sb.toString();
    }

    private static String safeManifestId(String value) {
        String cleaned = value.replaceAll("[^A-Za-z0-9._:-]", "-");
        if (cleaned.length() > 128) {
            cleaned = cleaned.substring(0, 128);
        }
        return cleaned;
    }

    private static Map<String, Object> parseObject(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            Object parsed = Json.parse(new String(out.toByteArray(), StandardCharsets.UTF_8));
            Map<String, Object> map = Json.asObject(parsed);
            if (map == null) {
                throw new IOException("不是 JSON 对象：" + file);
            }
            return map;
        } catch (Json.JsonException error) {
            throw new IOException("JSON 解析失败：" + file + "：" + error.getMessage(), error);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 给 rootfs 里的可执行文件补执行位（tar 模式位在 Java 侧不落盘，按标准目录启发式处理）。 */
    static int markExecutables(File versionDir) {
        if (versionDir == null || !versionDir.isDirectory()) {
            return 0;
        }
        int count = 0;
        for (String dir : new String[]{"rootfs/bin", "rootfs/sbin", "rootfs/usr/bin", "rootfs/usr/sbin",
                "rootfs/usr/libexec", "rootfs/opt/node/bin", "rootfs/lib", "rootfs/lib64",
                "rootfs/usr/lib", "rootfs/usr/local/bin"}) {
            count += markExecutablesUnder(new File(versionDir, dir));
        }
        return count;
    }

    private static int markExecutablesUnder(File dir) {
        File[] children = dir.listFiles();
        if (children == null) {
            return 0;
        }
        int count = 0;
        for (File child : children) {
            if (isSymlink(child)) {
                continue;
            }
            if (child.isDirectory()) {
                count += markExecutablesUnder(child);
                continue;
            }
            if (!child.isFile()) {
                continue;
            }
            String name = child.getName();
            boolean executable = name.startsWith("ld-") || name.startsWith("ld.") || name.startsWith("ld-linux")
                    || name.startsWith("loader") || name.startsWith("proot") || name.startsWith("sh")
                    || name.startsWith("bash") || name.startsWith("node") || name.startsWith("busybox")
                    || !name.contains(".");
            if (executable && !child.canExecute()) {
                //noinspection ResultOfMethodCallIgnored
                child.setExecutable(true, false);
                count++;
            }
        }
        return count;
    }

    private static boolean isSymlink(File file) {
        try {
            return !file.getCanonicalFile().equals(file.getAbsoluteFile());
        } catch (IOException error) {
            return true;
        }
    }

    static void deleteRecursively(File file) {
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
