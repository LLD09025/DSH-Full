package com.aifenduan.dshfull.hostapi;

import com.aifenduan.dshfull.json.Json;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 纯 Java 的本地 mock Host API 服务端（127.0.0.1，随机端口），用于 JVM 单测。
 *
 * <p>行为与 host-plugin 的 {@code host/1} 对齐：校验 {@code params.auth.token}，
 * 回显 host/hello、lifecycle/status、fs/*、session/list；可脚本化故障：</p>
 * <ul>
 *   <li>{@link #dropAfterRequests}：每条连接写 N 个应答后断开（测重连）；</li>
 *   <li>{@link #delayMs}：每个应答前 sleep（测请求超时）；</li>
 *   <li>{@link #failMethod}：指定方法返回 -32106；未注册方法 -32601。</li>
 * </ul>
 *
 * <p>记录 {@link #received} 供断言客户端确实把 auth 和参数发出去了。</p>
 */
public final class MockHostServer implements Closeable {

    public static final String TOKEN = "probe-token-0123456789abcdef"; // 测试用，非真实凭据

    private final String token;
    private final ServerSocket serverSocket;
    private final ExecutorService clients = Executors.newCachedThreadPool();
    private final Thread acceptor;

    private final AtomicInteger connectionCount = new AtomicInteger();
    private final CopyOnWriteArrayList<Map<String, Object>> receivedRequests =
            new CopyOnWriteArrayList<Map<String, Object>>();
    private final CopyOnWriteArrayList<String> clientFrames = new CopyOnWriteArrayList<String>();

    private volatile boolean closed;
    private volatile int dropAfterRequests = -1;
    private volatile long delayMs;
    private volatile String failMethod;
    private volatile int failTimes = -1; // -1 = 一直失败

    public MockHostServer(String token) throws IOException {
        this.token = token;
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        this.acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "mock-host-accept");
        this.acceptor.setDaemon(true);
        this.acceptor.start();
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    public String token() {
        return token;
    }

    public int connections() {
        return connectionCount.get();
    }

    public int requestsSeen() {
        return receivedRequests.size();
    }

    public List<Map<String, Object>> received() {
        return Collections.unmodifiableList(new ArrayList<Map<String, Object>>(receivedRequests));
    }

    /** 最近一次指定方法的参数对象（不含判断；找不到返回 null）。 */
    public Map<String, Object> lastParams(String method) {
        Map<String, Object> found = null;
        for (Map<String, Object> request : receivedRequests) {
            if (method.equals(request.get("method"))) {
                found = Json.asObject(request.get("params"));
            }
        }
        return found;
    }

    public List<String> rawFrames() {
        return Collections.unmodifiableList(new ArrayList<String>(clientFrames));
    }

    public void dropAfterRequests(int count) {
        this.dropAfterRequests = count;
    }

    public void setDelayMs(long delayMs) {
        this.delayMs = delayMs;
    }

    public void setFailMethod(String method, int times) {
        this.failMethod = method;
        this.failTimes = times;
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                final Socket socket = serverSocket.accept();
                connectionCount.incrementAndGet();
                // dropAfterRequests 只作用于"下一条连接"，避免重连后又被立刻断开。
                final int limit = dropAfterRequests;
                dropAfterRequests = -1;
                try {
                    clients.submit(new Runnable() {
                        @Override
                        public void run() {
                            serve(socket, limit);
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException stopped) {
                    // 关闭时提交被拒：正常现象，安静退出
                    try { socket.close(); } catch (IOException ignored) { }
                    return;
                }
            } catch (IOException error) {
                if (!closed) {
                    // 测试期间 accept 失败不阻塞用例收尾
                }
                return;
            }
        }
    }

    private void serve(Socket socket, int dropLimit) {
        Writer writer = null;
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            writer = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8);
            int served = 0;
            while (!closed) {
                String line = reader.readLine();
                if (line == null) {
                    return;
                }
                if (line.isEmpty()) {
                    continue;
                }
                clientFrames.add(line);
                Object handles = handle(line, writer);
                if (Boolean.FALSE.equals(handles)) {
                    return;
                }
                served++;
                if (dropLimit >= 0 && served >= dropLimit) {
                    return;
                }
            }
        } catch (IOException ignored) {
            // 连接断开即结束
        } finally {
            try {
                if (writer != null) {
                    writer.flush();
                }
            } catch (IOException ignored) {
                // 忽略
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // 忽略
            }
        }
    }

    /** @return FALSE 表示该连接要主动断开（无法写应答时） */
    private Object handle(String line, Writer writer) throws IOException {
        Object parsed;
        try {
            parsed = Json.parse(line);
        } catch (Exception error) {
            writeFrame(writer, errorFrame(null, -32700, "JSON 解析失败"));
            return Boolean.TRUE;
        }
        Map<String, Object> frame = Json.asObject(parsed);
        if (frame == null) {
            writeFrame(writer, errorFrame(null, -32600, "无效请求"));
            return Boolean.TRUE;
        }
        Object id = frame.get("id");
        String method = Json.str(frame.get("method"), null);
        Map<String, Object> params = Json.asObject(frame.get("params"));
        Map<String, Object> record = new LinkedHashMap<String, Object>();
        record.put("method", method);
        record.put("params", params);
        receivedRequests.add(record);

        if (delayMs > 0L) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }

        if (!authorized(params)) {
            writeFrame(writer, errorFrame(id, HostApiException.UNAUTHENTICATED, "认证失败",
                    Json.obj("kind", "unauthenticated", "retryable", Boolean.FALSE)));
            return Boolean.TRUE;
        }
        if (failMethod != null && failMethod.equals(method)) {
            if (failTimes < 0 || failTimes-- > 0) {
                writeFrame(writer, errorFrame(id, HostApiException.INTERNAL, "宿主内部错误",
                        Json.obj("kind", "internal", "retryable", Boolean.TRUE)));
                return Boolean.TRUE;
            }
            failMethod = null;
        }
        Object result = route(method, params);
        if (result == null) {
            writeFrame(writer, errorFrame(id, HostApiException.METHOD_NOT_FOUND, "方法不存在",
                    Json.obj("method", method)));
            return Boolean.TRUE;
        }
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("result", result);
        writeFrame(writer, response);
        return Boolean.TRUE;
    }

    private boolean authorized(Map<String, Object> params) {
        if (params == null) {
            return false;
        }
        Map<String, Object> auth = Json.asObject(params.get("auth"));
        if (auth == null) {
            return false;
        }
        Object supplied = auth.get("token");
        return supplied instanceof String && token.equals(supplied);
    }

    private Object route(String method, Map<String, Object> params) {
        if (HostApiClient.M_HOST_HELLO.equals(method)) {
            return helloResult();
        }
        if (HostApiClient.M_LIFECYCLE_STATUS.equals(method)) {
            return Json.obj("state", "running", "since", "2026-12-05T00:00:00.000Z",
                    "uptimeMs", Long.valueOf(1234L), "protocol", "host/1");
        }
        if (HostApiClient.M_FS_LIST.equals(method)) {
            return Json.obj("root", Json.str(params.get("root"), ""),
                    "path", Json.str(params.get("path"), ""),
                    "items", Json.arr(
                            Json.obj("name", "notes.txt", "type", "file", "size", Long.valueOf(12L)),
                            Json.obj("name", "sub", "type", "directory")),
                    "truncated", Boolean.FALSE);
        }
        if (HostApiClient.M_FS_READ.equals(method)) {
            boolean base64 = "base64".equals(Json.str(params.get("encoding"), "utf8"));
            return Json.obj("root", Json.str(params.get("root"), ""),
                    "path", Json.str(params.get("path"), ""),
                    "encoding", base64 ? "base64" : "utf8",
                    "content", base64 ? "aGVsbG8=" : "hello",
                    "bytes", Long.valueOf(5L));
        }
        if (HostApiClient.M_FS_WRITE.equals(method)) {
            String content = Json.str(params.get("content"), "");
            return Json.obj("root", Json.str(params.get("root"), ""),
                    "path", Json.str(params.get("path"), ""),
                    "bytes", Long.valueOf(content.length()),
                    "created", Boolean.valueOf(!Json.bool(params.get("overwrite"), false)));
        }
        if (HostApiClient.M_SESSION_LIST.equals(method)) {
            return Json.obj("items", Json.arr(Json.obj("id", "s1", "title", "第一条会话")),
                    "next", null);
        }
        if (HostApiClient.M_SESSION_SEARCH.equals(method)) {
            return Json.obj("hits", Json.arr(Json.obj("sessionId", "s1", "seq", Long.valueOf(3L))),
                    "next", null);
        }
        if (HostApiClient.M_MODELS_LIST.equals(method)) {
            return Json.obj("providers", Json.arr(Json.obj("id", "custom-kakouai",
                    "models", Json.arr("deepseek-v4.1-flash"))));
        }
        if (HostApiClient.M_DIAGNOSTICS_SUMMARY.equals(method)) {
            return Json.obj("node", "v24.22.1", "protocol", "host/1",
                    "services", Json.obj("sessions", Boolean.TRUE));
        }
        return null;
    }

    public Map<String, Object> helloResult() {
        return Json.obj(
                "protocol", "host/1",
                "supported", Json.arr("host/1"),
                "runtimeVersion", "dsh-full-dev",
                "dshVersion", "0.2.2-rc.1",
                "profile", "dsh-full",
                "since", "2026-12-05T00:00:00.000Z",
                "capabilities", Json.arr("host/hello", "host/lifecycle/status",
                        "host/fs/list", "host/fs/read", "host/fs/write", "host/session/list"),
                "fsRoots", Json.obj("workspace", Json.obj("writable", Boolean.TRUE)));
    }

    private static Map<String, Object> errorFrame(Object id, int code, String message) {
        return errorFrame(id, code, message, null);
    }

    private static Map<String, Object> errorFrame(Object id, int code, String message, Object data) {
        Map<String, Object> error = Json.obj("code", Long.valueOf(code), "message", message);
        if (data != null) {
            error.put("data", data);
        }
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.put("error", error);
        return frame;
    }

    private synchronized void writeFrame(Writer writer, Map<String, Object> frame) throws IOException {
        writer.write(Json.write(frame));
        writer.write('\n');
        writer.flush();
    }

    @Override
    public void close() {
        closed = true;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // 已关
        }
        clients.shutdownNow();
        try {
            clients.awaitTermination(500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
