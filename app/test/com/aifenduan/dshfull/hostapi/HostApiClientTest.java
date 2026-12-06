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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * {@link HostApiClient} 的纯 Java 单元测试：对本地 mock TCP 服务端跑真实 socket。
 *
 * <p>覆盖：连接/hello、lifecycle/status、fs/list/read/write、session/list、错误码映射、
 * 请求超时、断线重连、并发线程安全、状态回调，以及 token 不泄漏。</p>
 */
public final class HostApiClientTest {

    private static final long CONNECT_TIMEOUT_MS = 1500L;
    private static final long REQUEST_TIMEOUT_MS = 1500L;
    private static final long RECONNECT_DELAY_MS = 120L;

    private HostApiClientTest() {
    }

    public static void run() throws Exception {
        connectsAndCalls();
        mapsServerErrors();
        timesOutSlowRequests();
        reconnectsAfterDisconnect();
        isThreadSafe();
        reportsStates();
        failsCleanlyWithoutHandshake();
    }

    // ---------------- 用例 ----------------

    private static void connectsAndCalls() throws Exception {
        System.out.println("[hostapi] 连接 + 第一期方法");
        File dir = Files.createTempDirectory("dsh-hostapi-client").toFile();
        MockHostServer server = new MockHostServer(MockHostServer.TOKEN);
        HostApiClient client = newClient(writeHandshake(dir, server.port(), MockHostServer.TOKEN));
        try {
            client.start();
            TestSupport.check(client.awaitReady(4000L), "awaitReady 成功");
            TestSupport.eq("ready", client.state().wire(), "状态 ready");

            Map<String, Object> hello = client.hello();
            TestSupport.eq("host/1", hello.get("protocol"), "hello.protocol");
            TestSupport.check(client.capabilitiesOf(hello).size() >= 5, "hello.capabilities 非空");
            TestSupport.check(!Json.write(hello).contains(MockHostServer.TOKEN), "hello 结果不含 token");

            Map<String, Object> status = client.lifecycleStatus();
            TestSupport.eq("running", status.get("state"), "lifecycle/status.state");
            TestSupport.eq("host/1", status.get("protocol"), "lifecycle/status.protocol");

            Map<String, Object> list = client.fsList("workspace", "docs");
            List<Object> items = Json.asArray(list.get("items"));
            TestSupport.check(items != null && items.size() == 2, "fs/list 返回 2 项");
            Map<String, Object> listParams = server.lastParams(HostApiClient.M_FS_LIST);
            TestSupport.eq("workspace", listParams.get("root"), "fs/list 参数 root 透传");
            TestSupport.eq("docs", listParams.get("path"), "fs/list 参数 path 透传");
            TestSupport.eq(MockHostServer.TOKEN,
                    Json.asObject(listParams.get("auth")).get("token"), "请求带 params.auth.token");

            Map<String, Object> read = client.fsRead("workspace", "notes.txt", "utf8", Long.valueOf(1024L));
            TestSupport.eq("hello", read.get("content"), "fs/read utf8 内容");
            TestSupport.eq("utf8", read.get("encoding"), "fs/read encoding");
            Map<String, Object> readParams = server.lastParams(HostApiClient.M_FS_READ);
            TestSupport.eq(1024L, readParams.get("maxBytes"), "fs/read maxBytes 透传");

            Map<String, Object> write = client.fsWrite("workspace", "new.txt", "abcde", "utf8", false);
            TestSupport.eq(5L, write.get("bytes"), "fs/write 字节数");
            TestSupport.eq(Boolean.TRUE, write.get("created"), "fs/write created");

            Map<String, Object> sessions = client.sessionList(Json.obj("limit", Long.valueOf(10L)));
            TestSupport.check(Json.asArray(sessions.get("items")) != null, "session/list items");

            Map<String, Object> search = client.sessionSearch(Json.obj("q", "dsh"));
            TestSupport.check(Json.asArray(search.get("hits")) != null, "session/search hits");

            Map<String, Object> models = client.modelsList(null);
            TestSupport.check(Json.asArray(models.get("providers")) != null, "models/list providers");

            Map<String, Object> diagnostics = client.diagnosticsSummary();
            TestSupport.eq("host/1", diagnostics.get("protocol"), "diagnostics/summary protocol");

            TestSupport.check(!client.debugDescription().contains(MockHostServer.TOKEN),
                    "debugDescription 不含 token");
            TestSupport.check(!client.statusLine().contains(MockHostServer.TOKEN),
                    "statusLine 不含 token");
            TestSupport.check(client.lastHello() != null || client.lastHelloError() != null,
                    "自动 hello 有结果或明确错误");
        } finally {
            client.close();
            server.close();
            HostHandshakeTest.deleteRecursively(dir);
        }
    }

    private static void mapsServerErrors() throws Exception {
        System.out.println("[hostapi] 错误码映射");
        File dir = Files.createTempDirectory("dsh-hostapi-errors").toFile();
        File wrongDir = Files.createTempDirectory("dsh-hostapi-errors-wrong").toFile();
        MockHostServer server = new MockHostServer(MockHostServer.TOKEN);
        // 故意写错 token，验证 UNAUTHENTICATED 映射（独立目录，避免与正确 token 的握手文件互相覆盖）
        HostApiClient wrongToken = newClient(writeHandshake(wrongDir, server.port(), "wrong-token-0123456789"));
        HostApiClient client = newClient(writeHandshake(dir, server.port(), MockHostServer.TOKEN));
        try {
            wrongToken.start();
            TestSupport.check(wrongToken.awaitReady(4000L), "错误 token 也能建立 TCP 连接（认证在应用层）");
            try {
                wrongToken.hello();
                TestSupport.check(false, "错误 token 应被拒");
            } catch (HostApiException error) {
                TestSupport.eq(-32001, error.code(), "auth 失败 code -32001");
                TestSupport.eq("UNAUTHENTICATED", error.name(), "auth 失败映射 UNAUTHENTICATED");
                TestSupport.check(!error.retryable(), "UNAUTHENTICATED 不标记可重试");
                TestSupport.check(!error.getMessage().contains(MockHostServer.TOKEN), "auth 异常不含 token");
                TestSupport.check(!error.getMessage().contains("wrong-token"), "auth 异常不含提交的 token");
            }

            client.start();
            TestSupport.check(client.awaitReady(4000L), "正确 token 连接就绪");
            try {
                client.call("host/nope", null);
                TestSupport.check(false, "未知方法应报错");
            } catch (HostApiException error) {
                TestSupport.eq(-32601, error.code(), "未知方法 code -32601");
                TestSupport.eq("METHOD_NOT_FOUND", error.name(), "未知方法映射 METHOD_NOT_FOUND");
            }

            server.setFailMethod(HostApiClient.M_FS_LIST, 1);
            try {
                client.fsList("workspace", "x");
                TestSupport.check(false, "注入的宿主内部错误应抛出");
            } catch (HostApiException error) {
                TestSupport.eq(-32106, error.code(), "内部错误 code -32106");
                TestSupport.eq("INTERNAL", error.name(), "内部错误映射 INTERNAL");
                TestSupport.check(error.retryable(), "INTERNAL 标记可重试");
            }
            TestSupport.check(Json.asArray(client.fsList("workspace", "x").get("items")) != null,
                    "宿主错误恢复后同方法可重试成功");
        } finally {
            wrongToken.close();
            client.close();
            server.close();
            HostHandshakeTest.deleteRecursively(dir);
            HostHandshakeTest.deleteRecursively(wrongDir);
        }
    }

    private static void timesOutSlowRequests() throws Exception {
        System.out.println("[hostapi] 请求超时");
        File dir = Files.createTempDirectory("dsh-hostapi-timeout").toFile();
        MockHostServer server = new MockHostServer(MockHostServer.TOKEN);
        HostApiClient client = new HostApiClient(HostApiClient.fileProvider(
                writeHandshake(dir, server.port(), MockHostServer.TOKEN)),
                CONNECT_TIMEOUT_MS, 250L, RECONNECT_DELAY_MS, 0, false);
        try {
            client.start();
            TestSupport.check(client.awaitReady(4000L), "连接就绪");
            server.setDelayMs(800L);
            long startedAt = System.currentTimeMillis();
            try {
                client.hello();
                TestSupport.check(false, "慢应答应超时");
            } catch (HostApiException error) {
                TestSupport.eq("TIMEOUT", error.name(), "超时映射 TIMEOUT");
                TestSupport.check(error.retryable(), "TIMEOUT 可重试");
            }
            long elapsed = System.currentTimeMillis() - startedAt;
            TestSupport.check(elapsed < 3000L, "超时在 3s 内返回（实际 " + elapsed + "ms）");

            server.setDelayMs(0L);
            Thread.sleep(900L); // 等 mock 把上一条慢请求的延时走完，避免第二次请求排队超时
            TestSupport.check(client.hello().get("protocol") != null, "超时后通道仍可用");
        } finally {
            client.close();
            server.close();
            HostHandshakeTest.deleteRecursively(dir);
        }
    }

    private static void reconnectsAfterDisconnect() throws Exception {
        System.out.println("[hostapi] 断线重连");
        File dir = Files.createTempDirectory("dsh-hostapi-reconnect").toFile();
        MockHostServer server = new MockHostServer(MockHostServer.TOKEN);
        // 关闭自动 hello，让"每个连接只有一条请求"的脚本可预测
        HostApiClient client = new HostApiClient(HostApiClient.fileProvider(
                writeHandshake(dir, server.port(), MockHostServer.TOKEN)),
                CONNECT_TIMEOUT_MS, REQUEST_TIMEOUT_MS, RECONNECT_DELAY_MS, 0, false);
        try {
            server.dropAfterRequests(1);
            client.start();
            TestSupport.check(client.awaitReady(4000L), "首次连接就绪");
            TestSupport.eq("host/1", client.hello().get("protocol"), "首轮 hello 成功");

            // 服务端已断开：等客户端离开 READY，再等自动重连
            TestSupport.check(waitForNotReady(client, 3000L), "断开后状态离开 ready");
            TestSupport.check(client.awaitReady(5000L), "自动重连回到 ready");
            TestSupport.eq("host/1", client.hello().get("protocol"), "重连后 hello 成功");
            TestSupport.check(server.connections() >= 2,
                    "服务端看到至少 2 条连接（实际 " + server.connections() + "）");
            TestSupport.check(client.reconnectCount() >= 1, "reconnectCount >= 1");
        } finally {
            client.close();
            server.close();
            HostHandshakeTest.deleteRecursively(dir);
        }
    }

    private static void isThreadSafe() throws Exception {
        System.out.println("[hostapi] 并发线程安全 + token 不泄漏");
        File dir = Files.createTempDirectory("dsh-hostapi-threads").toFile();
        MockHostServer server = new MockHostServer(MockHostServer.TOKEN);
        final HostApiClient client = newClient(writeHandshake(dir, server.port(), MockHostServer.TOKEN));
        final List<String> leaked = new CopyOnWriteArrayList<String>();
        try {
            client.addStateListener(new HostApiClient.StateListener() {
                @Override
                public void onStateChanged(HostApiClient.State state, String detail) {
                    if (detail != null && detail.contains(MockHostServer.TOKEN)) {
                        leaked.add("state detail");
                    }
                }
            });
            client.start();
            TestSupport.check(client.awaitReady(4000L), "并发用例连接就绪");

            final int threads = 6;
            final int perThread = 4;
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(threads);
            final List<String> failures = Collections.synchronizedList(new ArrayList<String>());
            for (int t = 0; t < threads; t++) {
                final int index = t;
                Thread thread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            start.await(2000L, TimeUnit.MILLISECONDS);
                            for (int i = 0; i < perThread; i++) {
                                Map<String, Object> result = client.fsList("workspace", "t" + index + "/" + i);
                                List<Object> items = Json.asArray(result.get("items"));
                                if (items == null || items.size() != 2) {
                                    failures.add("线程 " + index + " 结果不对");
                                }
                            }
                        } catch (Exception error) {
                            failures.add("线程 " + index + " 失败：" + error.getMessage());
                        } finally {
                            done.countDown();
                        }
                    }
                }, "hostapi-test-" + t);
                thread.start();
            }
            start.countDown();
            TestSupport.check(done.await(10L, TimeUnit.SECONDS), "并发请求在 10s 内完成");
            TestSupport.check(failures.isEmpty(), "并发请求全部成功（失败 " + failures.size() + "）");
            TestSupport.check(leaked.isEmpty(), "状态回调 detail 不含 token");
            TestSupport.check(!client.debugDescription().contains(MockHostServer.TOKEN),
                    "debugDescription 不含 token");
        } finally {
            client.close();
            server.close();
            HostHandshakeTest.deleteRecursively(dir);
        }
    }

    private static void reportsStates() throws Exception {
        System.out.println("[hostapi] 状态回调");
        File dir = Files.createTempDirectory("dsh-hostapi-states").toFile();
        MockHostServer server = new MockHostServer(MockHostServer.TOKEN);
        final HostApiClient client = newClient(writeHandshake(dir, server.port(), MockHostServer.TOKEN));
        final List<String> states = new CopyOnWriteArrayList<String>();
        try {
            client.addStateListener(new HostApiClient.StateListener() {
                @Override
                public void onStateChanged(HostApiClient.State state, String detail) {
                    states.add(state.wire());
                }
            });
            client.start();
            TestSupport.check(client.awaitReady(4000L), "监听用例连接就绪");
            client.stop();
            TestSupport.check(states.contains("connecting"), "观察到 connecting");
            TestSupport.check(states.contains("ready"), "观察到 ready");
            TestSupport.check(states.contains("stopped"), "观察到 stopped");
            TestSupport.eq("stopped", client.state().wire(), "stop 后状态 stopped");
        } finally {
            client.close();
            server.close();
            HostHandshakeTest.deleteRecursively(dir);
        }
    }

    private static void failsCleanlyWithoutHandshake() throws Exception {
        System.out.println("[hostapi] 握手缺失时的行为");
        File dir = Files.createTempDirectory("dsh-hostapi-missing").toFile();
        File missing = HostHandshakeFiles.defaultFile(dir);
        HostApiClient client = newClient(missing);
        try {
            client.start();
            TestSupport.check(!client.awaitReady(700L), "没有握手文件时永远不 ready");
            TestSupport.check(!client.state().wire().equals("ready"), "状态不是 ready");
            try {
                client.call(HostApiClient.M_HOST_HELLO, null);
                TestSupport.check(false, "无握手时调用应失败");
            } catch (HostApiException error) {
                TestSupport.eq("NOT_CONNECTED", error.name(), "无握手 → NOT_CONNECTED");
                TestSupport.check(error.retryable(), "NOT_CONNECTED 可重试");
            }
            TestSupport.check(client.detail() != null && !client.detail().contains(MockHostServer.TOKEN),
                    "重连 detail 无 token");
        } finally {
            client.close();
            HostHandshakeTest.deleteRecursively(dir);
        }
    }

    // ---------------- helpers ----------------

    private static HostApiClient newClient(File handshakeFile) {
        return new HostApiClient(HostApiClient.fileProvider(handshakeFile),
                CONNECT_TIMEOUT_MS, REQUEST_TIMEOUT_MS, RECONNECT_DELAY_MS, 0, true);
    }

    private static File writeHandshake(File appFilesDir, int port, String token) throws Exception {
        File dshHome = new File(appFilesDir, "dsh-home");
        if (!dshHome.isDirectory() && !dshHome.mkdirs() && !dshHome.isDirectory()) {
            throw new IllegalStateException("无法创建 " + dshHome);
        }
        File file = new File(dshHome, "host-handshake.json");
        Writer writer = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8);
        try {
            writer.write(Json.write(Json.obj("protocol", "host/1", "transport", "tcp-jsonrpc-lines",
                    "host", "127.0.0.1", "port", Long.valueOf(port), "token", token)));
        } finally {
            writer.close();
        }
        Set<PosixFilePermission> owner = new HashSet<PosixFilePermission>();
        owner.add(PosixFilePermission.OWNER_READ);
        owner.add(PosixFilePermission.OWNER_WRITE);
        try {
            Files.setPosixFilePermissions(file.toPath(), owner);
        } catch (Exception ignored) {
            // 非 POSIX 平台（Android API 24/25）跳过；客户端的权限检查也跟着跳过
        }
        return file;
    }

    private static boolean waitForNotReady(HostApiClient client, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!client.isReady()) {
                return true;
            }
            Thread.sleep(20L);
        }
        return !client.isReady();
    }
}
