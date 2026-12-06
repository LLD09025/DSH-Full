package com.aifenduan.dshfull.runtime;

import com.aifenduan.dshfull.json.Json;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 运行时 payload 清单（runtime-host.md §4.2）。
 *
 * <p>第一阶段（离线导入）用「本地安装清单」：在文档契约基础上要求
 * {@code integrity.files[]}（逐文件 path/size/sha256）与 {@code integrity.treeDigest}，
 * 这样 staging 树可以在不联网、不验签的情况下被完整校验。</p>
 *
 * <p>带 {@code channels[].parts[]} 的是网络 manifest：必须 Ed25519 验签，
 * 而本 App 目前没有内置公钥（没有签名产物），所以 {@link RuntimeInstaller#install}
 * 会拒绝它，不跳过验签。</p>
 */
public final class RuntimeManifest {

    public static final int SUPPORTED_SCHEMA = 1;
    public static final String PRODUCT = "DSH";

    /** 与 runtime-host.md §6.2 一致的上限，防 zip-bomb / 磁盘打满。 */
    public static final long MAX_FILE_BYTES = 512L * 1024L * 1024L;
    public static final long MAX_TREE_BYTES = 1536L * 1024L * 1024L;
    public static final int MAX_FILES = 30_000;
    public static final int MAX_PATH_LENGTH = 512;

    private static final Pattern MANIFEST_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");
    private static final Pattern SEMVER = Pattern.compile("^\\d+\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.-]+)?$");
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /** 清单里的一个普通文件。 */
    public static final class FileEntry {
        public final String path;
        public final long size;
        public final String sha256;

        FileEntry(String path, long size, String sha256) {
            this.path = path;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    /** integrity.signature：网络 manifest 的 Ed25519 签名块。 */
    public static final class Signature {
        public final String algo;
        public final String keyId;
        public final String sig;

        Signature(String algo, String keyId, String sig) {
            this.algo = algo;
            this.keyId = keyId;
            this.sig = sig;
        }

        public boolean isEd25519() {
            return "ed25519".equalsIgnoreCase(algo == null ? "" : algo);
        }
    }

    private final String sourceName;
    private final String rawJson;
    private final String manifestId;
    private final String version;
    private final String abi;
    private final String dshVersion;
    private final String entry;
    private final List<String> requiredFiles;
    private final long requiredFreeBytes;
    private final List<FileEntry> files;
    private final Map<String, FileEntry> filesByPath;
    private final String treeDigest;
    private final Signature signature;
    private final int minAndroidSdk;
    private final List<String> compatibilityAbis;
    private final boolean online;

    private RuntimeManifest(Builder builder) {
        this.sourceName = builder.sourceName;
        this.rawJson = builder.rawJson;
        this.manifestId = builder.manifestId;
        this.version = builder.version;
        this.abi = builder.abi;
        this.dshVersion = builder.dshVersion;
        this.entry = builder.entry;
        this.requiredFiles = Collections.unmodifiableList(builder.requiredFiles);
        this.requiredFreeBytes = builder.requiredFreeBytes;
        this.files = Collections.unmodifiableList(builder.files);
        this.filesByPath = Collections.unmodifiableMap(builder.filesByPath);
        this.treeDigest = builder.treeDigest;
        this.signature = builder.signature;
        this.minAndroidSdk = builder.minAndroidSdk;
        this.compatibilityAbis = Collections.unmodifiableList(builder.compatibilityAbis);
        this.online = builder.online;
    }

    // ---------------- 读取入口 ----------------

    public static RuntimeManifest parse(File manifestFile) throws RuntimeManifestException {
        if (manifestFile == null || !manifestFile.isFile()) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                    "清单文件不存在：" + manifestFile);
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(manifestFile);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            return parse(new String(out.toByteArray(), StandardCharsets.UTF_8),
                    manifestFile.getAbsolutePath());
        } catch (IOException e) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.IO,
                    "读清单失败：" + e.getMessage(), e);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    public static RuntimeManifest parse(String json, String sourceName) throws RuntimeManifestException {
        Object parsed;
        try {
            parsed = Json.parse(json);
        } catch (Json.JsonException e) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON,
                    "清单不是合法 JSON：" + e.getMessage(), e);
        }
        Map<String, Object> root = Json.asObject(parsed);
        if (root == null) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON, "清单根节点必须是对象");
        }

        Builder b = new Builder();
        b.sourceName = sourceName == null ? "<string>" : sourceName;
        b.rawJson = json;

        int schemaVersion = (int) Json.lng(root.get("schemaVersion"), -1);
        if (schemaVersion != SUPPORTED_SCHEMA) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.UNSUPPORTED_SCHEMA,
                    "不支持的 schemaVersion：" + schemaVersion + "（本机只认 " + SUPPORTED_SCHEMA + "）");
        }
        if (!PRODUCT.equals(Json.str(root.get("product"), ""))) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.UNSUPPORTED_PRODUCT,
                    "清单 product 必须是 " + PRODUCT);
        }
        b.manifestId = requireString(root.get("manifestId"), RuntimeManifestException.Code.BAD_MANIFEST_ID,
                "manifestId");
        if (!MANIFEST_ID.matcher(b.manifestId).matches()) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_MANIFEST_ID,
                    "manifestId 含非法字符：" + b.manifestId);
        }

        Map<String, Object> runtime = Json.asObject(root.get("runtime"));
        if (runtime == null) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON, "缺 runtime 对象");
        }
        b.version = requireString(runtime.get("version"), RuntimeManifestException.Code.BAD_VERSION,
                "runtime.version");
        if (!SEMVER.matcher(b.version).matches() || !RuntimeLayout.isSafeVersionName(b.version)) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_VERSION,
                    "runtime.version 必须是不含路径分隔符的语义化版本：" + b.version);
        }
        b.abi = requireString(runtime.get("abi"), RuntimeManifestException.Code.BAD_ABI, "runtime.abi");
        b.dshVersion = Json.str(runtime.get("dshVersion"), null);

        Map<String, Object> install = Json.asObject(root.get("install"));
        if (install == null) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON, "缺 install 对象");
        }
        b.entry = requireString(install.get("entry"), RuntimeManifestException.Code.ENTRY_MISSING,
                "install.entry");
        requireSafePath(b.entry, "install.entry");
        b.requiredFreeBytes = Math.max(0L, Json.lng(install.get("requiredFreeBytes"), 0L));
        List<Object> requiredRaw = Json.asArray(install.get("requiredFiles"));
        if (requiredRaw != null) {
            for (Object item : requiredRaw) {
                String path = Json.str(item, null);
                if (path == null) {
                    throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON,
                            "install.requiredFiles 里有非字符串");
                }
                requireSafePath(path, "install.requiredFiles");
                b.requiredFiles.add(path);
            }
        }

        Map<String, Object> integrity = Json.asObject(root.get("integrity"));
        if (integrity == null) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON, "缺 integrity 对象");
        }
        b.treeDigest = normalizeDigest(requireString(integrity.get("treeDigest"),
                RuntimeManifestException.Code.TREE_DIGEST_MISMATCH, "integrity.treeDigest"));
        Map<String, Object> signature = Json.asObject(integrity.get("signature"));
        if (signature != null) {
            b.signature = new Signature(
                    Json.str(signature.get("algo"), null),
                    Json.str(signature.get("keyId"), null),
                    Json.str(signature.get("sig"), null));
        }

        List<Object> filesRaw = Json.asArray(integrity.get("files"));
        if (filesRaw == null || filesRaw.isEmpty()) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON,
                    "integrity.files 不能为空（离线安装需要逐文件哈希）");
        }
        if (filesRaw.size() > MAX_FILES) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.TOO_MANY_FILES,
                    "文件数超上限：" + filesRaw.size());
        }
        Set<String> seenLower = new HashSet<String>();
        long totalBytes = 0L;
        for (Object item : filesRaw) {
            Map<String, Object> fileObj = Json.asObject(item);
            if (fileObj == null) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON,
                        "integrity.files 里有非对象项");
            }
            String path = requireString(fileObj.get("path"), RuntimeManifestException.Code.PATH_UNSAFE,
                    "integrity.files[].path");
            requireSafePath(path, "integrity.files[].path");
            if (!seenLower.add(path.toLowerCase(Locale.ROOT))) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.DUPLICATE_PATH,
                        "重复路径：" + path);
            }
            long size = Json.lng(fileObj.get("size"), -1L);
            if (size < 0) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON,
                        "文件大小非法：" + path);
            }
            if (size > MAX_FILE_BYTES) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.FILE_TOO_LARGE,
                        "单文件超上限：" + path);
            }
            totalBytes += size;
            String sha = normalizeDigest(requireString(fileObj.get("sha256"),
                    RuntimeManifestException.Code.HASH_MISMATCH, "integrity.files[].sha256"));
            FileEntry entryFile = new FileEntry(path, size, sha);
            b.files.add(entryFile);
            b.filesByPath.put(path, entryFile);
        }
        if (totalBytes > MAX_TREE_BYTES) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.TREE_TOO_LARGE,
                    "payload 总大小超上限：" + totalBytes);
        }
        if (!b.filesByPath.containsKey(b.entry)) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.ENTRY_MISSING,
                    "install.entry 不在 integrity.files 里：" + b.entry);
        }
        for (String required : b.requiredFiles) {
            if (!b.filesByPath.containsKey(required)) {
                throw new RuntimeManifestException(RuntimeManifestException.Code.REQUIRED_FILE_MISSING,
                        "requiredFiles 不在 integrity.files 里：" + required);
            }
        }
        String recomputed = computeTreeDigest(b.files);
        if (!recomputed.equals(b.treeDigest)) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.TREE_DIGEST_MISMATCH,
                    "清单自身 treeDigest 与 files[] 不一致（清单被改过？）");
        }

        Map<String, Object> compatibility = Json.asObject(root.get("compatibility"));
        if (compatibility != null) {
            b.minAndroidSdk = (int) Json.lng(compatibility.get("minAndroidSdk"), 0L);
            List<Object> abis = Json.asArray(compatibility.get("abis"));
            if (abis != null) {
                for (Object item : abis) {
                    String value = Json.str(item, null);
                    if (value != null && !value.isEmpty()) {
                        b.compatibilityAbis.add(value);
                    }
                }
            }
        }
        List<Object> channels = Json.asArray(root.get("channels"));
        if (channels != null) {
            for (Object channelObj : channels) {
                Map<String, Object> channel = Json.asObject(channelObj);
                List<Object> parts = channel == null ? null : Json.asArray(channel.get("parts"));
                if (parts != null && !parts.isEmpty()) {
                    b.online = true;
                    break;
                }
            }
        }
        return new RuntimeManifest(b);
    }

    // ---------------- 设备校验 ----------------

    /** abi 与 minAndroidSdk 必须匹配，否则不安装（不是"警告后继续"）。 */
    public void validateForDevice(String deviceAbi, int sdkInt) throws RuntimeManifestException {
        if (deviceAbi == null || deviceAbi.isEmpty()) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.ABI_MISMATCH, "设备 ABI 未知");
        }
        boolean abiOk = deviceAbi.equals(abi);
        for (String candidate : compatibilityAbis) {
            if (deviceAbi.equals(candidate)) {
                abiOk = true;
                break;
            }
        }
        if (!abiOk) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.ABI_MISMATCH,
                    "payload ABI=" + abi + " 与设备 " + deviceAbi + " 不符");
        }
        if (minAndroidSdk > 0 && sdkInt < minAndroidSdk) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.MIN_SDK_TOO_HIGH,
                    "需要 Android SDK ≥ " + minAndroidSdk + "，当前 " + sdkInt);
        }
    }

    // ---------------- 访问器 ----------------

    public String sourceName() {
        return sourceName;
    }

    public String rawJson() {
        return rawJson;
    }

    public String manifestId() {
        return manifestId;
    }

    public String version() {
        return version;
    }

    public String abi() {
        return abi;
    }

    public String dshVersion() {
        return dshVersion;
    }

    public String entry() {
        return entry;
    }

    public List<String> requiredFiles() {
        return requiredFiles;
    }

    public long requiredFreeBytes() {
        return requiredFreeBytes;
    }

    public List<FileEntry> files() {
        return files;
    }

    public FileEntry file(String path) {
        return filesByPath.get(path);
    }

    public String treeDigest() {
        return treeDigest;
    }

    public Signature signature() {
        return signature;
    }

    public boolean isOnline() {
        return online;
    }

    /** 供 Ed25519 验签：canonical JSON（去掉 integrity.signature 后重新序列化）。 */
    public byte[] canonicalBytesForSignature() throws RuntimeManifestException {
        Object parsed;
        try {
            parsed = Json.parse(rawJson);
        } catch (Json.JsonException e) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.BAD_JSON,
                    "清单无法重新解析：" + e.getMessage(), e);
        }
        Map<String, Object> root = Json.asObject(parsed);
        Map<String, Object> integrity = root == null ? null : Json.asObject(root.get("integrity"));
        if (integrity != null) {
            integrity.remove("signature");
        }
        return Json.write(root).getBytes(StandardCharsets.UTF_8);
    }

    // ---------------- 摘要工具 ----------------

    /** 整树摘要：按路径排序后对 "path\tsize\tsha256\n" 的 UTF-8 字节串取 SHA-256。 */
    public static String computeTreeDigest(List<FileEntry> entries) {
        List<FileEntry> sorted = new ArrayList<FileEntry>(entries);
        Collections.sort(sorted, new Comparator<FileEntry>() {
            @Override
            public int compare(FileEntry a, FileEntry b) {
                return compareUtf8(a.path, b.path);
            }
        });
        MessageDigest digest = sha256();
        for (FileEntry entry : sorted) {
            byte[] line = (entry.path + "\t" + entry.size + "\t" + entry.sha256 + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            digest.update(line);
        }
        return toHex(digest.digest());
    }

    public static String sha256Hex(File file) throws IOException {
        MessageDigest digest = sha256();
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) > 0) {
                digest.update(buffer, 0, count);
            }
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
        return toHex(digest.digest());
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out[i * 2] = HEX[value >>> 4];
            out[i * 2 + 1] = HEX[value & 0x0f];
        }
        return new String(out);
    }

    private static int compareUtf8(String a, String b) {
        byte[] left = a.getBytes(StandardCharsets.UTF_8);
        byte[] right = b.getBytes(StandardCharsets.UTF_8);
        int length = Math.min(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int diff = (left[i] & 0xff) - (right[i] & 0xff);
            if (diff != 0) {
                return diff;
            }
        }
        return left.length - right.length;
    }

    // ---------------- 校验工具 ----------------

    /** 路径必须是相对、规范、无穿越的 posix 路径；不满足直接抛 PATH_UNSAFE。 */
    public static void requireSafePath(String path, String field) throws RuntimeManifestException {
        String reason = unsafePathReason(path);
        if (reason != null) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.PATH_UNSAFE,
                    field + " 不安全（" + reason + "）：" + path);
        }
    }

    /** 返回不安全原因；null = 安全。 */
    public static String unsafePathReason(String path) {
        if (path == null || path.isEmpty()) {
            return "空路径";
        }
        if (path.length() > MAX_PATH_LENGTH) {
            return "路径过长";
        }
        if (path.startsWith("/")) {
            return "绝对路径";
        }
        if (path.endsWith("/")) {
            return "以 / 结尾";
        }
        if (path.indexOf('\\') >= 0) {
            return "含反斜杠";
        }
        if (path.indexOf(':') >= 0) {
            return "含盘符/冒号";
        }
        if (path.indexOf('\0') >= 0) {
            return "含 NUL";
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return "含控制字符";
            }
        }
        if (path.equals("payload.json") || path.equals("STAMP.json")) {
            return "与安装器生成的元数据文件冲突";
        }
        String[] segments = path.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) {
                return "空路径段（//）";
            }
            if (".".equals(segment) || "..".equals(segment)) {
                return "路径穿越（. / ..）";
            }
            if (segment.length() > 255) {
                return "路径段过长";
            }
        }
        return null;
    }

    static String normalizeDigest(String value) throws RuntimeManifestException {
        if (value == null) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.HASH_MISMATCH, "摘要为空");
        }
        String digest = value.startsWith("sha256:") ? value.substring("sha256:".length()) : value;
        if (!HEX64.matcher(digest).matches()) {
            throw new RuntimeManifestException(RuntimeManifestException.Code.HASH_MISMATCH,
                    "摘要不是 64 位十六进制：" + value);
        }
        return digest.toLowerCase(Locale.ROOT);
    }

    private static String requireString(Object value, RuntimeManifestException.Code code, String field)
            throws RuntimeManifestException {
        String text = Json.str(value, null);
        if (text == null || text.isEmpty()) {
            throw new RuntimeManifestException(code, field + " 缺失或不是字符串");
        }
        return text;
    }

    private static final class Builder {
        String sourceName;
        String rawJson;
        String manifestId;
        String version;
        String abi;
        String dshVersion;
        String entry;
        List<String> requiredFiles = new ArrayList<String>();
        long requiredFreeBytes;
        List<FileEntry> files = new ArrayList<FileEntry>();
        Map<String, FileEntry> filesByPath = new LinkedHashMap<String, FileEntry>();
        String treeDigest;
        Signature signature;
        int minAndroidSdk;
        List<String> compatibilityAbis = new ArrayList<String>();
        boolean online;
    }

    /** 便于测试与诊断：把清单摘要成一行。 */
    @Override
    public String toString() {
        return "RuntimeManifest{" + manifestId + ", v" + version + ", abi=" + abi
                + ", files=" + files.size() + ", online=" + online + "}";
    }
}
