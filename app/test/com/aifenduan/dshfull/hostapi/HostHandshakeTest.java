package com.aifenduan.dshfull.hostapi;

import com.aifenduan.dshfull.TestSupport;
import com.aifenduan.dshfull.json.Json;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashSet;
import java.util.Set;

/**
 * 握手解析 / 文件读取 / 权限 / 错误码映射的单元测试。
 */
public final class HostHandshakeTest {

    private HostHandshakeTest() {
    }

    public static void run() throws Exception {
        parsesValidHandshake();
        rejectsBadHandshakes();
        readsHandshakeFile();
        rejectsLoosePermissions();
        mapsErrorCodes();
    }

    private static void parsesValidHandshake() throws Exception {
        System.out.println("[hostapi] 握手解析");
        HostHandshake handshake = HostHandshake.fromJsonText(
                Json.write(Json.obj("protocol", "host/1", "transport", "tcp-jsonrpc-lines",
                        "host", "127.0.0.1", "port", Long.valueOf(43210),
                        "token", MockHostServer.TOKEN)));
        TestSupport.eq("host/1", handshake.protocol(), "protocol");
        TestSupport.eq("tcp-jsonrpc-lines", handshake.transport(), "transport");
        TestSupport.eq("127.0.0.1", handshake.host(), "host");
        TestSupport.eq(43210L, Long.valueOf(handshake.port()), "port");
        TestSupport.eq(MockHostServer.TOKEN, handshake.token(), "token 保留在内存对象");
        TestSupport.eq("127.0.0.1:43210", handshake.endpoint(), "endpoint");
        TestSupport.check(handshake.describe().contains("127.0.0.1:43210"), "describe 含 endpoint");
        TestSupport.check(!handshake.describe().contains(MockHostServer.TOKEN), "describe 不含 token");
        TestSupport.check(!handshake.toString().contains(MockHostServer.TOKEN), "toString 不含 token");
    }

    private static void rejectsBadHandshakes() {
        System.out.println("[hostapi] 握手拒绝非法输入");
        expectInvalid("协议不对", Json.obj("protocol", "host/2", "transport", "tcp-jsonrpc-lines",
                "host", "127.0.0.1", "port", Long.valueOf(1), "token", MockHostServer.TOKEN));
        expectInvalid("传输不对", Json.obj("protocol", "host/1", "transport", "unix",
                "host", "127.0.0.1", "port", Long.valueOf(1), "token", MockHostServer.TOKEN));
        expectInvalid("非回环", Json.obj("protocol", "host/1", "transport", "tcp-jsonrpc-lines",
                "host", "8.8.8.8", "port", Long.valueOf(1), "token", MockHostServer.TOKEN));
        expectInvalid("端口 0", Json.obj("protocol", "host/1", "transport", "tcp-jsonrpc-lines",
                "host", "127.0.0.1", "port", Long.valueOf(0), "token", MockHostServer.TOKEN));
        expectInvalid("端口越界", Json.obj("protocol", "host/1", "transport", "tcp-jsonrpc-lines",
                "host", "127.0.0.1", "port", Long.valueOf(70000), "token", MockHostServer.TOKEN));
        expectInvalid("token 太短", Json.obj("protocol", "host/1", "transport", "tcp-jsonrpc-lines",
                "host", "127.0.0.1", "port", Long.valueOf(1), "token", "short"));
        expectInvalid("token 含空格", Json.obj("protocol", "host/1", "transport", "tcp-jsonrpc-lines",
                "host", "127.0.0.1", "port", Long.valueOf(1), "token", "bad token value 123"));
        expectInvalidText("不是 JSON", "{\"protocol\":");
        expectInvalidText("空内容", "");
    }

    private static void readsHandshakeFile() throws Exception {
        System.out.println("[hostapi] 握手文件读取");
        File dir = Files.createTempDirectory("dsh-hostapi-test").toFile();
        File dshHome = new File(dir, "dsh-home");
        TestSupport.check(dshHome.mkdirs(), "创建 dsh-home 目录");
        File file = HostHandshakeFiles.defaultFile(dir);
        TestSupport.eq(new File(dshHome, "host-handshake.json").getAbsolutePath(),
                file.getAbsolutePath(), "defaultFile 路径 = filesDir/dsh-home/host-handshake.json");
        TestSupport.eq("/root/.dsh/host-handshake.json", HostHandshakeFiles.GUEST_PATH,
                "guest 路径 = /root/.dsh/host-handshake.json（proot 绑定）");

        writeHandshake(file, 45678, MockHostServer.TOKEN);
        ownerOnly(file);
        HostHandshake loaded = HostHandshakeFiles.read(file);
        TestSupport.eq(45678L, Long.valueOf(loaded.port()), "读取端口");
        TestSupport.eq(MockHostServer.TOKEN, loaded.token(), "读取 token（仅内存）");

        // 不存在 / 不是文件 / 空文件
        File missing = new File(dir, "dsh-home/missing.json");
        expectHandshakeError(missing, "HANDSHAKE_MISSING", "缺失文件");
        File empty = new File(dir, "dsh-home/empty.json");
        writeText(empty, "");
        expectHandshakeError(empty, "HANDSHAKE_INVALID", "空文件");
        File oversize = new File(dir, "dsh-home/oversize.json");
        StringBuilder big = new StringBuilder(70000);
        while (big.length() < 70000) {
            big.append('x');
        }
        writeText(oversize, big.toString());
        expectHandshakeError(oversize, "HANDSHAKE_INVALID", "超大文件");

        deleteRecursively(dir);
    }

    private static void rejectsLoosePermissions() throws Exception {
        System.out.println("[hostapi] 权限 0600 检查");
        File dir = Files.createTempDirectory("dsh-hostapi-perm").toFile();
        File probe = new File(dir, "probe");
        writeText(probe, "x");
        if (HostHandshakeFiles.ownerOnlyPermissions(probe) == null) {
            // 平台不支持 POSIX 权限（Android API 24/25）时跳过，不误报失败
            TestSupport.check(true, "平台无 POSIX 权限：跳过 0600 用例");
            deleteRecursively(dir);
            return;
        }
        new File(dir, "dsh-home").mkdirs();
        File file = HostHandshakeFiles.defaultFile(dir);
        writeHandshake(file, 12345, MockHostServer.TOKEN);
        Set<PosixFilePermission> loose = new HashSet<PosixFilePermission>();
        loose.add(PosixFilePermission.OWNER_READ);
        loose.add(PosixFilePermission.OWNER_WRITE);
        loose.add(PosixFilePermission.GROUP_READ);
        loose.add(PosixFilePermission.OTHERS_READ);
        Files.setPosixFilePermissions(file.toPath(), loose);
        expectHandshakeError(file, "HANDSHAKE_INVALID", "0644 权限被拒");
        TestSupport.check(Boolean.FALSE.equals(HostHandshakeFiles.ownerOnlyPermissions(file)),
                "ownerOnlyPermissions 识别过宽权限");
        deleteRecursively(dir);
    }

    private static void mapsErrorCodes() {
        System.out.println("[hostapi] 错误码映射");
        TestSupport.eq("UNAUTHENTICATED", HostApiException.codeName(-32001), "-32001");
        TestSupport.eq("BAD_REQUEST", HostApiException.codeName(-32100), "-32100");
        TestSupport.eq("NOT_FOUND", HostApiException.codeName(-32101), "-32101");
        TestSupport.eq("UNAVAILABLE", HostApiException.codeName(-32102), "-32102");
        TestSupport.eq("CONFLICT", HostApiException.codeName(-32103), "-32103");
        TestSupport.eq("POLICY_DENIED", HostApiException.codeName(-32104), "-32104");
        TestSupport.eq("RESTART_REQUIRED", HostApiException.codeName(-32105), "-32105");
        TestSupport.eq("INTERNAL", HostApiException.codeName(-32106), "-32106");
        TestSupport.eq("METHOD_NOT_FOUND", HostApiException.codeName(-32601), "-32601");
        TestSupport.eq("INVALID_PARAMS", HostApiException.codeName(-32602), "-32602");
        TestSupport.eq("TIMEOUT", HostApiException.codeName(HostApiException.CODE_TIMEOUT), "timeout 私有码");
        TestSupport.eq("RPC_ERROR", HostApiException.codeName(-99999), "未知码兜底");
        TestSupport.check(HostApiException.retryableWire(-32102), "UNAVAILABLE 可重试");
        TestSupport.check(!HostApiException.retryableWire(-32001), "UNAUTHENTICATED 不重试");
        TestSupport.check(HostApiException.retryableLocal(HostApiException.CODE_DISCONNECTED), "DISCONNECTED 可重试");
    }

    // ---------------- helpers ----------------

    private static void expectInvalid(String label, Object handshakeJson) {
        try {
            HostHandshake.fromJson(handshakeJson);
            TestSupport.check(false, label + " 应被拒绝");
        } catch (HostApiException error) {
            TestSupport.eq("HANDSHAKE_INVALID", error.name(), label + " → HANDSHAKE_INVALID");
            TestSupport.check(!error.getMessage().contains(MockHostServer.TOKEN), label + " 异常不含 token");
        }
    }

    private static void expectInvalidText(String label, String text) {
        try {
            HostHandshake.fromJsonText(text);
            TestSupport.check(false, label + " 应被拒绝");
        } catch (HostApiException error) {
            TestSupport.eq("HANDSHAKE_INVALID", error.name(), label + " → HANDSHAKE_INVALID");
        }
    }

    private static void expectHandshakeError(File file, String expectedName, String label) {
        try {
            HostHandshakeFiles.read(file);
            TestSupport.check(false, label + " 应失败");
        } catch (HostApiException error) {
            TestSupport.eq(expectedName, error.name(), label + " → " + expectedName);
            TestSupport.check(!error.getMessage().contains(MockHostServer.TOKEN), label + " 异常不含 token");
        }
    }

    private static void writeHandshake(File file, int port, String token) throws Exception {
        writeText(file, Json.write(Json.obj("protocol", "host/1", "transport", "tcp-jsonrpc-lines",
                "host", "127.0.0.1", "port", Long.valueOf(port), "token", token)));
    }

    private static void ownerOnly(File file) throws Exception {
        Set<PosixFilePermission> owner = new HashSet<PosixFilePermission>();
        owner.add(PosixFilePermission.OWNER_READ);
        owner.add(PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(file.toPath(), owner);
    }

    private static void writeText(File file, String text) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IllegalStateException("无法创建目录 " + parent);
        }
        Writer writer = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8);
        try {
            writer.write(text);
        } finally {
            writer.close();
        }
    }

    static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }
}
